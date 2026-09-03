package me.snowmii.lumina.engine

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import net.minecraft.client.Minecraft
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicInteger

/** Maximum targeted source invalidation records consumed by one GI frame. */
internal const val GIVER_TAKER_SOURCE_CHANGE_CAPACITY = 256

/** Compact section-coordinate change batch shared by scene capture and GI maintenance. */
data class GiverTakerSourceChanges(
    val sectionKeys: LongArray,
    val overflow: Boolean = false,
)

internal class GiverTakerSourceChangeQueue {
    private val pending = ConcurrentLinkedQueue<Long>()

    fun offer(sectionKey: Long) {
        pending += sectionKey
    }

    fun drain(maxRecords: Int = GIVER_TAKER_SOURCE_CHANGE_CAPACITY): GiverTakerSourceChanges {
        require(maxRecords > 0)
        val records = LongArray(maxRecords)
        var count = 0
        var overflow = false
        while (true) {
            val key = pending.poll() ?: break
            if (count < maxRecords) records[count++] = key else overflow = true
        }
        return GiverTakerSourceChanges(records.copyOf(count), overflow)
    }
}

/** HW BLAS input: compact packed section triangles. */
data class SectionAccelBuild(val key: Long, val revision: Int, val epoch: Long)

data class SectionAccelArrays(
    val vertices: FloatArray,
    val attrs: FloatArray,
    val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    companion object {
        val EMPTY = SectionAccelArrays(FloatArray(0), FloatArray(0), 0, 0)
    }
}

data class PreparedBlas(
    val vertices: FloatArray,
    val primitiveRefs: IntArray,
    val opaqueTriCount: Int,
    val geometryCounts: IntArray,
    val meshes: Map<MeshId, CanonicalMeshSnapshot>,
) {
    val triangleCount: Int get() = geometryCounts.sum()
    companion object { val EMPTY = PreparedBlas(FloatArray(0), IntArray(0), 0, IntArray(0), emptyMap()) }
}

internal fun prepareBlas(
    accel: SectionAccelArrays,
    geometry: SectionGeometry,
    meshes: Map<MeshId, CanonicalMeshSnapshot>,
): PreparedBlas {
    var opaqueCount = accel.opaqueTriCount
    var nonOpaqueCount = accel.nonOpaqueTriCount
    for (placement in geometry.placements) {
        val count = meshes.getValue(placement.meshId).mesh.primitiveCount
        if (canonicalLayerIsOpaque(placement.outputLayer)) opaqueCount += count else nonOpaqueCount += count
    }
    val total = opaqueCount + nonOpaqueCount
    val vertices = FloatArray(total * 9)
    val primitiveRefs = IntArray(total)
    var opaqueCursor = 0
    var nonOpaqueCursor = opaqueCount

    fun append(source: FloatArray, sourceOffset: Int, ref: Int, opaque: Boolean, tx: Float = 0f, ty: Float = 0f, tz: Float = 0f) {
        val destination = if (opaque) opaqueCursor++ else nonOpaqueCursor++
        val vertexOffset = destination * 9
        for (i in 0 until 9) {
            vertices[vertexOffset + i] = source[sourceOffset + i] + when (i % 3) {
                0 -> tx
                1 -> ty
                else -> tz
            }
        }
        primitiveRefs[destination] = ref
    }

    for (primitive in 0 until accel.opaqueTriCount) {
        append(accel.vertices, primitive * 9, SceneAcceleration.FALLBACK_PRIMITIVE_REF or primitive, true)
    }
    for (primitive in 0 until accel.nonOpaqueTriCount) {
        val sourcePrimitive = accel.opaqueTriCount + primitive
        append(accel.vertices, sourcePrimitive * 9, SceneAcceleration.FALLBACK_PRIMITIVE_REF or sourcePrimitive, false)
    }
    for ((placementIndex, placement) in geometry.placements.withIndex()) {
        val snapshot = meshes.getValue(placement.meshId)
        val opaque = canonicalLayerIsOpaque(placement.outputLayer)
        for (primitive in 0 until snapshot.mesh.primitiveCount) {
            check(primitive <= SceneAcceleration.CANONICAL_PRIMITIVE_MASK) {
                "mesh ${placement.meshId} has too many primitives for packed reference"
            }
            append(
                snapshot.vertices,
                primitive * 9,
                (placementIndex shl 16) or primitive,
                opaque,
                placement.localX,
                placement.localY,
                placement.localZ,
            )
        }
    }
    check(opaqueCursor == opaqueCount && nonOpaqueCursor == total) { "prepared BLAS counts do not match" }
    val geometryCounts = when {
        opaqueCount > 0 && nonOpaqueCount > 0 -> intArrayOf(opaqueCount, nonOpaqueCount)
        opaqueCount > 0 -> intArrayOf(opaqueCount)
        else -> intArrayOf(nonOpaqueCount)
    }
    return PreparedBlas(vertices, primitiveRefs, opaqueCount, geometryCounts, meshes)
}

internal fun supersedes(
    currentSourceRevision: Long,
    currentRevision: Int,
    incomingSourceRevision: Long,
    incomingRevision: Int,
): Boolean = currentSourceRevision > incomingSourceRevision ||
    currentSourceRevision == incomingSourceRevision && currentRevision >= incomingRevision

private const val CAMERA_ENTRY_FACE = -1
private const val UNKNOWN_CONNECTIVITY = -1L
private const val FULL_FACE_CONNECTIVITY = (1L shl 36) - 1L
internal const val ALL_SECTION_FACES = 63
private const val AIR_SECTION_SIZE = 16
private const val AIR_SECTION_VOLUME = AIR_SECTION_SIZE * AIR_SECTION_SIZE * AIR_SECTION_SIZE

internal fun cameraAirFaceMask(solidCells: ByteArray, startX: Int, startY: Int, startZ: Int): Int {
    require(solidCells.size == AIR_SECTION_VOLUME) { "section solid mask must have 4096 cells" }
    fun index(x: Int, y: Int, z: Int) = x + y * AIR_SECTION_SIZE + z * AIR_SECTION_SIZE * AIR_SECTION_SIZE
    val start = index(startX, startY, startZ)
    if (solidCells[start].toInt() != 0) return ALL_SECTION_FACES

    val visited = BooleanArray(AIR_SECTION_VOLUME)
    val queue = IntArray(AIR_SECTION_VOLUME)
    var read = 0
    var write = 0
    var faces = 0
    visited[start] = true
    queue[write++] = start
    while (read < write) {
        val cell = queue[read++]
        val x = cell % AIR_SECTION_SIZE
        val y = cell / AIR_SECTION_SIZE % AIR_SECTION_SIZE
        val z = cell / (AIR_SECTION_SIZE * AIR_SECTION_SIZE)
        for (direction in Direction.entries) {
            val nx = x + direction.stepX
            val ny = y + direction.stepY
            val nz = z + direction.stepZ
            if (nx !in 0 until AIR_SECTION_SIZE || ny !in 0 until AIR_SECTION_SIZE || nz !in 0 until AIR_SECTION_SIZE) {
                faces = faces or (1 shl direction.ordinal)
                continue
            }
            val neighbor = index(nx, ny, nz)
            if (!visited[neighbor] && solidCells[neighbor].toInt() == 0) {
                visited[neighbor] = true
                queue[write++] = neighbor
            }
        }
    }
    return faces
}

internal fun reachableSectionKeys(
    cameraX: Int,
    cameraY: Int,
    cameraZ: Int,
    radius: Int,
    cameraExitMask: Int = ALL_SECTION_FACES,
    connectivity: (Long) -> Long?,
): Set<Long> {
    data class State(val key: Long, val incomingFace: Int)

    val cameraKey = SectionPos.asLong(cameraX, cameraY, cameraZ)
    val reachable = HashSet<Long>()
    val openVisited = HashSet<Long>()
    val faceVisited = HashSet<State>()
    val queue = ArrayDeque<State>()
    val connectivityCache = HashMap<Long, Long>()
    fun facePairs(key: Long): Long? {
        val packed = connectivityCache.getOrPut(key) { connectivity(key) ?: UNKNOWN_CONNECTIVITY }
        return packed.takeUnless { it == UNKNOWN_CONNECTIVITY }
    }
    queue += State(cameraKey, CAMERA_ENTRY_FACE)
    openVisited += cameraKey
    reachable += cameraKey

    while (queue.isNotEmpty()) {
        val state = queue.removeFirst()
        val x = SectionPos.x(state.key)
        val y = SectionPos.y(state.key)
        val z = SectionPos.z(state.key)
        val facePairs = facePairs(state.key)
        for (outgoing in Direction.entries) {
            if (state.incomingFace == CAMERA_ENTRY_FACE && state.key == cameraKey &&
                cameraExitMask and (1 shl outgoing.ordinal) == 0
            ) continue
            if (state.incomingFace != CAMERA_ENTRY_FACE && facePairs != null) {
                val bit = state.incomingFace * Direction.entries.size + outgoing.ordinal
                if (facePairs and (1L shl bit) == 0L) continue
            }
            val nx = x + outgoing.stepX
            val ny = y + outgoing.stepY
            val nz = z + outgoing.stepZ
            if (
                kotlin.math.abs(nx - cameraX) > radius ||
                kotlin.math.abs(ny - cameraY) > radius ||
                kotlin.math.abs(nz - cameraZ) > radius
            ) continue
            val neighbor = SectionPos.asLong(nx, ny, nz)
            reachable += neighbor
            if (neighbor in openVisited) continue
            val neighborConnectivity = facePairs(neighbor)
            if (neighborConnectivity == null || neighborConnectivity == FULL_FACE_CONNECTIVITY) {
                if (openVisited.add(neighbor)) queue += State(neighbor, CAMERA_ENTRY_FACE)
            } else {
                val next = State(neighbor, outgoing.opposite.ordinal)
                if (faceVisited.add(next)) queue += next
            }
        }
    }
    return reachable
}

internal class ReachabilityCache(private val executor: Executor = ForkJoinPool.commonPool()) {
    private data class Key(val cameraKey: Long, val cameraCell: Int, val radius: Int, val connectivityRevision: Long)
    private data class Result(val key: Key, val reachable: Set<Long>)

    private var current: Result? = null
    private var pending: CompletableFuture<Result>? = null

    /** Returns matching published topology, or null while one worker computation is in flight. */
    @Synchronized
    fun getOrSchedule(
        cameraKey: Long,
        cameraCell: Int,
        radius: Int,
        connectivityRevision: Long,
        compute: () -> Set<Long>,
    ): Set<Long>? {
        val key = Key(cameraKey, cameraCell, radius, connectivityRevision)
        pending?.takeIf(CompletableFuture<Result>::isDone)?.let { completed ->
            runCatching { completed.getNow(null) }.getOrNull()?.let { current = it }
            pending = null
        }
        current?.takeIf { it.key == key }?.let { return it.reachable }
        if (pending == null) {
            pending = CompletableFuture.supplyAsync({ Result(key, compute()) }, executor)
        }
        return null
    }

    @Synchronized
    fun clear() {
        current = null
        pending = null
    }
}

internal data class AccelerationSelection(
    val pendingUploads: List<SectionBuildPacket>,
    val pendingRetires: List<Long>,
    val hasPendingWork: Boolean,
    /** Null keeps the last GPU snapshot while replacement topology computes. */
    val reachableSections: Set<Long>?,
)

/** Host-side HW ray scene: section mesh capture → BLAS inputs. */
class HardwareRayScene : AutoCloseable {
    private val cachedSections = ConcurrentHashMap<Long, HwSectionUpdate>()
    private val latestCaptureStarts = ConcurrentHashMap<Long, Long>()
    private val publicationLock = Any()

    internal fun <T> withStableUpdates(block: () -> T): T {
        synchronized(publicationLock) {
            return block()
        }
    }
    private val recaptureQueue = ConcurrentLinkedQueue<Long>()
    private val queuedRecaptures = ConcurrentHashMap.newKeySet<Long>()
    private val giverTakerSourceChanges = GiverTakerSourceChangeQueue()
    private val nextRevision = AtomicInteger()
    internal val buildScheduler = AccelerationBuildScheduler()
    private val reachabilityCache = ReachabilityCache()
    private var connectivityRevision = 0L

    @Volatile private var revision = 0L
    @Volatile private var invalidate = false

    private var level: Any? = null
    private var cameraSection = Long.MIN_VALUE

    fun consumeInvalidate(): Boolean {
        if (!invalidate) return false
        invalidate = false
        return true
    }

    /** Whether this section is inside the BLAS keep cube and worth scanning. */
    fun wantsSection(sectionPos: SectionPos): Boolean {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        return inKeepRange(
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            SectionPos.blockToSectionCoord(camera.x),
            SectionPos.blockToSectionCoord(camera.y),
            SectionPos.blockToSectionCoord(camera.z),
            keepRadius(),
        )
    }

    internal fun markUncompiled(sectionKey: Long) {
        synchronized(publicationLock) {
            val update = cachedSections[sectionKey] ?: return
            latestCaptureStarts[sectionKey] = Long.MAX_VALUE
            if (update.connectivity != null) connectivityRevision++
            update.connectivity = null
            buildScheduler.offerRetire(sectionKey)
        }
    }

    internal fun markCaptureStarted(sectionKey: Long, sourceRevision: Long) {
        synchronized(publicationLock) {
            latestCaptureStarts.compute(sectionKey) { _, current ->
                if (current == Long.MAX_VALUE) sourceRevision else maxOf(current ?: Long.MIN_VALUE, sourceRevision)
            }
            cachedSections[sectionKey]?.let {
                if (it.connectivity != null) connectivityRevision++
                it.connectivity = null
            }
        }
    }

    internal fun capture(sectionPos: SectionPos, capture: SectionCapture) {
        val key = sectionPos.asLong()
        val fallbackSignature = packedTrianglesSignature(capture.fallback)
        val geometry = capture.canonical.geometry
        val alreadyCurrent = synchronized(publicationLock) {
            val sourceRevision = capture.canonical.sourceRevision
            if (sourceRevision != Long.MIN_VALUE && latestCaptureStarts[key]?.let { it > sourceRevision } == true) {
                return@synchronized true
            }
            val observed = cachedSections[key] ?: return@synchronized false
            if (sourceRevision != Long.MIN_VALUE && observed.sourceRevision >= sourceRevision) {
                return@synchronized true
            }
            val identical = observed.epoch == capture.epoch &&
                observed.fallbackSignature == fallbackSignature &&
                observed.geometry.placements.contentEquals(geometry.placements) &&
                observed.geometry.shading.contentEquals(geometry.shading) &&
                observed.solidCells.contentEquals(capture.cells) &&
                observed.lightCells.contentEquals(capture.lightCells) &&
                observed.connectivity == capture.connectivity
            if (identical) observed.sourceRevision = maxOf(observed.sourceRevision, capture.canonical.sourceRevision)
            identical
        }
        if (alreadyCurrent) return

        val captureRevision = nextRevision.incrementAndGet()
        val meshes = GeometryStore.snapshots(capture.epoch, geometry.placements.map { it.meshId }) ?: return
        val accel = packHwSectionAccel(capture.fallback)
        stampTriangleRevisions(accel.attrs, captureRevision)
        val prepared = prepareBlas(accel, geometry, meshes)
        val sizing = if (prepared.triangleCount == 0) BlasSizing.EMPTY else BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount)
        val cost = if (prepared.triangleCount == 0) AccelerationBuildCost.EMPTY else BlasSizer.computeCost(prepared, geometry, accel.attrs.size, capture.lightCells.size, sizing)
        val debugBounds = computeSectionDebugBounds(sectionPos.x(), sectionPos.y(), sectionPos.z(), prepared.triangleCount)
        val packet = SectionBuildPacket(
            key = key,
            epoch = capture.epoch,
            sectionX = sectionPos.x(),
            sectionY = sectionPos.y(),
            sectionZ = sectionPos.z(),
            accel = accel,
            prepared = prepared,
            sourceRevision = capture.canonical.sourceRevision,
            geometry = geometry,
            lightCells = capture.lightCells,
            revision = captureRevision,
            sizing = sizing,
            cost = cost,
            debugBounds = debugBounds,
        )
        val update = HwSectionUpdate(
            capture.epoch,
            Minecraft.getInstance().level,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            accel, prepared, geometry, capture.cells.copyOf(), capture.lightCells, capture.connectivity, fallbackSignature,
            capture.canonical.sourceRevision, captureRevision,
            packet = packet,
        )
        val published = synchronized(publicationLock) {
            val accepted = GeometryStore.withCurrentEpoch(capture.epoch) {
                var changed = false
                cachedSections.compute(key) { _, current ->
                    if (current != null && supersedes(
                        current.sourceRevision, current.revision, update.sourceRevision, captureRevision,
                    )) return@compute current
                    changed = true
                    update
                }
                changed
            } ?: false
            if (accepted) {
                queuedRecaptures.remove(key)
                buildScheduler.offerBuild(packet)
                connectivityRevision++
                revision++
            }
            accepted
        }
        if (!published) return
    }

    fun upload(): Boolean {
        val currentLevel = Minecraft.getInstance().level
        if (currentLevel == null) {
            return clearSceneState()
        }
        if (level !== currentLevel) {
            clearSceneState()
            level = currentLevel
            drainRecaptures(currentLevel)
            return true
        }
        drainRecaptures(currentLevel)

        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        val newCameraSection = SectionPos.asLong(cameraX, cameraY, cameraZ)
        val cameraMoved = cameraSection != newCameraSection

        val evicted = cachedSections.entries.removeIf { (_, update) ->
            val out = !inKeepRange(update.x, update.y, update.z, cameraX, cameraY, cameraZ, radius)
            if (out) buildScheduler.offerRetire(update.key)
            out
        }
        latestCaptureStarts.keys.removeIf { key ->
            !inKeepRange(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), cameraX, cameraY, cameraZ, radius)
        }
        if (evicted) {
            connectivityRevision++
            revision++
        }

        if (cameraMoved) {
            val previous = cameraSection
            cameraSection = newCameraSection
            if (previous != Long.MIN_VALUE) {
                val previousX = SectionPos.x(previous)
                val previousY = SectionPos.y(previous)
                val previousZ = SectionPos.z(previous)
                for (dx in -radius..radius) {
                    for (dy in -radius..radius) {
                        for (dz in -radius..radius) {
                            val sx = cameraX + dx
                            val sy = cameraY + dy
                            val sz = cameraZ + dz
                            if (inKeepRange(sx, sy, sz, previousX, previousY, previousZ, radius)) continue
                            val key = SectionPos.asLong(sx, sy, sz)
                            if (!cachedSections.containsKey(key)) queueRecapture(key)
                        }
                    }
                }
            }
        }

        return false
    }

    /** Clears CPU-side scene state and requests GPU acceleration invalidation. Returns true when state was live. */
    private fun clearSceneState(): Boolean {
        val hadWorld = level != null || cachedSections.isNotEmpty()
        level = null
        cameraSection = Long.MIN_VALUE
        cachedSections.clear()
        latestCaptureStarts.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        giverTakerSourceChanges.drain()
        reachabilityCache.clear()
        buildScheduler.clear()
        invalidate = true
        connectivityRevision++
        revision++
        return hadWorld
    }

    internal fun hadActiveWorld(): Boolean = level != null

    internal fun accelerationSelection(
        cameraX: Int,
        cameraY: Int,
        cameraZ: Int,
        currentResidentKeys: Set<Long> = emptySet(),
        isResidentUpToDate: (key: Long, revision: Int) -> Boolean = { _, _ -> false },
        availableTransientBytes: Long = Long.MAX_VALUE,
        currentEpoch: Long = GeometryStore.epoch(),
    ): AccelerationSelection {
        val radius = LuminaConfig.accelSectionRadius
        val cameraKey = SectionPos.asLong(cameraX, cameraY, cameraZ)
        val cameraPosition = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val localX = Math.floorMod(kotlin.math.floor(cameraPosition.x).toInt(), AIR_SECTION_SIZE)
        val localY = Math.floorMod(kotlin.math.floor(cameraPosition.y).toInt(), AIR_SECTION_SIZE)
        val localZ = Math.floorMod(kotlin.math.floor(cameraPosition.z).toInt(), AIR_SECTION_SIZE)
        val cameraCell = localX + localY * AIR_SECTION_SIZE + localZ * AIR_SECTION_SIZE * AIR_SECTION_SIZE
        val cameraExitMask = cachedSections[cameraKey]?.let {
            cameraAirFaceMask(it.solidCells, localX, localY, localZ)
        } ?: ALL_SECTION_FACES
        val reachable = reachabilityCache.getOrSchedule(cameraKey, cameraCell, radius, connectivityRevision) {
            reachableSectionKeys(cameraX, cameraY, cameraZ, radius, cameraExitMask) { key ->
                cachedSections[key]?.connectivity
            }
        }
        if (reachable == null) {
            return AccelerationSelection(emptyList(), emptyList(), buildScheduler.hasPendingWork(), null)
        }
        val schedule = buildScheduler.schedule(
            cameraSectionX = cameraX,
            cameraSectionY = cameraY,
            cameraSectionZ = cameraZ,
            sectionRadius = radius,
            reachableSections = reachable,
            currentResidentKeys = currentResidentKeys,
            isResidentUpToDate = isResidentUpToDate,
            availableTransientBytes = availableTransientBytes,
            currentEpoch = currentEpoch,
        )
        return AccelerationSelection(
            pendingUploads = schedule.builds,
            pendingRetires = schedule.retires,
            hasPendingWork = buildScheduler.hasPendingWork(),
            reachableSections = reachable,
        )
    }

    /** Drop captures when model/atlas epoch changes; old MeshIds must never cross epochs. */
    fun invalidateGeometryEpoch() {
        cachedSections.clear()
        latestCaptureStarts.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        giverTakerSourceChanges.drain()
        reachabilityCache.clear()
        buildScheduler.clear()
        invalidate = true
        connectivityRevision++
        revision++
    }

    fun releaseCpuAfterAccel(accelerated: Collection<SectionAccelBuild>) {
        for (built in accelerated) {
            val update = cachedSections[built.key] ?: continue
            if (update.epoch == built.epoch && update.revision == built.revision) {
                // Invalidate giver sources only after matching BLAS/TLAS publication succeeds.
                giverTakerSourceChanges.offer(built.key)
                update.accel = SectionAccelArrays.EMPTY
                update.prepared = PreparedBlas.EMPTY.copy(meshes = update.prepared.meshes)
                update.uploadPending = false
            }
        }
    }

    fun requestRecapture(culledKeys: Collection<Long>) {
        for (key in culledKeys) {
            // Culls become visible to giver maintenance only after acceleration commit.
            giverTakerSourceChanges.offer(key)
            buildScheduler.offerRetire(key)
            val update = cachedSections[key] ?: continue
            if (!update.uploadPending) queueRecapture(key)
        }
    }

    /** Drain section changes since last GI frame; overflow is a hard-invalidation request. */
    fun drainGiverTakerSourceChanges(): GiverTakerSourceChanges = giverTakerSourceChanges.drain()

    fun refreshAccelRadius() {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        for (dx in -radius..radius) for (dy in -radius..radius) for (dz in -radius..radius) {
            val key = SectionPos.asLong(cameraX + dx, cameraY + dy, cameraZ + dz)
            val update = cachedSections[key]
            if (update == null || !update.uploadPending) queueRecapture(key)
        }
    }

    override fun close() {
        cachedSections.clear()
        latestCaptureStarts.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        giverTakerSourceChanges.drain()
        buildScheduler.clear()
        level = null
        cameraSection = Long.MIN_VALUE
        invalidate = true
        connectivityRevision++
        revision++
    }

    private fun keepRadius(): Int = LuminaConfig.accelSectionRadius

    private fun inKeepRange(
        x: Int, y: Int, z: Int,
        cameraX: Int, cameraY: Int, cameraZ: Int,
        radius: Int,
    ): Boolean =
        kotlin.math.abs(x - cameraX) <= radius &&
            kotlin.math.abs(y - cameraY) <= radius &&
            kotlin.math.abs(z - cameraZ) <= radius

    private fun queueRecapture(sectionKey: Long) {
        if (!queuedRecaptures.add(sectionKey)) return
        recaptureQueue += sectionKey
    }

    private fun drainRecaptures(level: net.minecraft.client.multiplayer.ClientLevel) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        var submitted = 0
        while (submitted < 8) {
            val key = recaptureQueue.poll() ?: break
            queuedRecaptures.remove(key)
            val x = SectionPos.x(key)
            val y = SectionPos.y(key)
            val z = SectionPos.z(key)
            if (!inKeepRange(x, y, z, cameraX, cameraY, cameraZ, radius)) continue
            level.setSectionRangeDirty(x, y, z, x, y, z)
            submitted++
        }
    }

    private class HwSectionUpdate(
        val epoch: Long,
        val level: Any?,
        val x: Int,
        val y: Int,
        val z: Int,
        var accel: SectionAccelArrays,
        var prepared: PreparedBlas,
        val geometry: SectionGeometry,
        val solidCells: ByteArray,
        val lightCells: ByteArray,
        @Volatile var connectivity: Long?,
        val fallbackSignature: PackedTrianglesSignature,
        var sourceRevision: Long,
        val revision: Int,
        var uploadPending: Boolean = true,
        var packet: SectionBuildPacket? = null,
    ) {
        val key: Long get() = SectionPos.asLong(x, y, z)
        fun isInHwAccelRange(cameraX: Int, cameraY: Int, cameraZ: Int, radius: Int): Boolean =
            kotlin.math.abs(x - cameraX) <= radius &&
                kotlin.math.abs(y - cameraY) <= radius &&
                kotlin.math.abs(z - cameraZ) <= radius
    }
}

// ponytail: compact hashes avoid retaining fallback CPU triangles; use a full digest if collisions ever reproduce.
internal data class PackedTrianglesSignature(val count: Int, val dataHash: Int, val metaHash: Int)

internal fun packedTrianglesSignature(triangles: PackedTriangles) = PackedTrianglesSignature(
    triangles.count,
    triangles.posUvLight.contentHashCode(),
    triangles.meta.contentHashCode(),
)

internal fun stampTriangleRevisions(attrs: FloatArray, revision: Int) {
    for (index in 18 until attrs.size step SceneAcceleration.NON_OPAQUE_ATTR_FLOATS) {
        attrs[index] = revision.toFloat()
    }
}

/** Expand packed section tris into section-local BLAS verts + non-opaque attrs. */
internal fun packHwSectionAccel(packed: PackedTriangles): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0
    var nonOpaqueCount = 0
    for (i in 0 until packed.count) {
        if (PackedTriangles.opaque(packed.meta[i])) opaqueCount++ else nonOpaqueCount++
    }
    val vertices = FloatArray((opaqueCount + nonOpaqueCount) * 9)
    val attrs = FloatArray((opaqueCount + nonOpaqueCount) * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS)
    var opaqueIndex = 0
    var nonOpaqueIndex = opaqueCount
    for (i in 0 until packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val d = packed.posUvLight
        val opaque = PackedTriangles.opaque(packed.meta[i])
        val out = if (opaque) opaqueIndex++ else nonOpaqueIndex++
        val dst = out * 9
        val p0x = d[base]
        val p0y = d[base + 1]
        val p0z = d[base + 2]
        val p1x = d[base + 3]
        val p1y = d[base + 4]
        val p1z = d[base + 5]
        val p2x = d[base + 6]
        val p2y = d[base + 7]
        val p2z = d[base + 8]
        vertices[dst] = p0x
        vertices[dst + 1] = p0y
        vertices[dst + 2] = p0z
        vertices[dst + 3] = p1x
        vertices[dst + 4] = p1y
        vertices[dst + 5] = p1z
        vertices[dst + 6] = p2x
        vertices[dst + 7] = p2y
        vertices[dst + 8] = p2z
        writeTriangleAttrs(
            attrs,
            out * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS,
            if (PackedTriangles.translucent(packed.meta[i])) 1f else 0f,
            d[base + 15],
            d[base + 9], d[base + 10],
            d[base + 11], d[base + 12],
            d[base + 13], d[base + 14],
            p0x, p0y, p0z,
            p1x, p1y, p1z,
            p2x, p2y, p2z,
            d[base + 16], d[base + 17], d[base + 18],
        )
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

/**
 * Attr layout (19 floats): translucent, emission, UV0..UV2, geometric normal,
 * tangent, handedness, RGB vertex tint, BLAS capture revision.
 */
internal fun writeTriangleAttrs(
    attrs: FloatArray,
    a: Int,
    translucent: Float,
    emissionLevel: Float,
    u0: Float, v0: Float,
    u1: Float, v1: Float,
    u2: Float, v2: Float,
    p0x: Float, p0y: Float, p0z: Float,
    p1x: Float, p1y: Float, p1z: Float,
    p2x: Float, p2y: Float, p2z: Float,
    tintR: Float, tintG: Float, tintB: Float,
) {
    attrs[a] = translucent
    attrs[a + 1] = emissionLevel
    attrs[a + 2] = u0
    attrs[a + 3] = v0
    attrs[a + 4] = u1
    attrs[a + 5] = v1
    attrs[a + 6] = u2
    attrs[a + 7] = v2

    val e1x = p1x - p0x
    val e1y = p1y - p0y
    val e1z = p1z - p0z
    val e2x = p2x - p0x
    val e2y = p2y - p0y
    val e2z = p2z - p0z
    var nx = e1y * e2z - e1z * e2y
    var ny = e1z * e2x - e1x * e2z
    var nz = e1x * e2y - e1y * e2x
    val nLen = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
    if (nLen > 1e-8f) {
        nx /= nLen
        ny /= nLen
        nz /= nLen
    } else {
        nx = 0f
        ny = 1f
        nz = 0f
    }

    val duv1x = u1 - u0
    val duv1y = v1 - v0
    val duv2x = u2 - u0
    val duv2y = v2 - v0
    val det = duv1x * duv2y - duv2x * duv1y
    var tx: Float
    var ty: Float
    var tz: Float
    var handedness = 1f
    if (kotlin.math.abs(det) > 1e-12f) {
        val r = 1f / det
        tx = (e1x * duv2y - e2x * duv1y) * r
        ty = (e1y * duv2y - e2y * duv1y) * r
        tz = (e1z * duv2y - e2z * duv1y) * r
        val ndt = nx * tx + ny * ty + nz * tz
        tx -= nx * ndt
        ty -= ny * ndt
        tz -= nz * ndt
        val tLen = kotlin.math.sqrt(tx * tx + ty * ty + tz * tz)
        if (tLen > 1e-8f) {
            tx /= tLen
            ty /= tLen
            tz /= tLen
            val bx = (-e1x * duv2x + e2x * duv1x) * r
            val by = (-e1y * duv2x + e2y * duv1x) * r
            val bz = (-e1z * duv2x + e2z * duv1x) * r
            val cx = ny * tz - nz * ty
            val cy = nz * tx - nx * tz
            val cz = nx * ty - ny * tx
            handedness = if (cx * bx + cy * by + cz * bz < 0f) -1f else 1f
        } else {
            val basis = orphanTangent(nx, ny, nz)
            tx = basis[0]
            ty = basis[1]
            tz = basis[2]
        }
    } else {
        val basis = orphanTangent(nx, ny, nz)
        tx = basis[0]
        ty = basis[1]
        tz = basis[2]
    }

    attrs[a + 8] = nx
    attrs[a + 9] = ny
    attrs[a + 10] = nz
    attrs[a + 11] = tx
    attrs[a + 12] = ty
    attrs[a + 13] = tz
    attrs[a + 14] = handedness
    attrs[a + 15] = tintR
    attrs[a + 16] = tintG
    attrs[a + 17] = tintB
    attrs[a + 18] = 0f
}

private fun orphanTangent(nx: Float, ny: Float, nz: Float): FloatArray {
    val tx: Float
    val ty: Float
    val tz: Float
    if (kotlin.math.abs(ny) < 0.999f) {
        // cross((0,1,0), n)
        tx = nz
        ty = 0f
        tz = -nx
    } else {
        // cross((1,0,0), n)
        tx = 0f
        ty = -nz
        tz = ny
    }
    val tLen = kotlin.math.sqrt(tx * tx + ty * ty + tz * tz)
    return if (tLen > 1e-8f) floatArrayOf(tx / tLen, ty / tLen, tz / tLen) else floatArrayOf(1f, 0f, 0f)
}

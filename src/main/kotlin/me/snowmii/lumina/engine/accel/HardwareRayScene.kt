package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.core.SectionPos
import net.minecraft.core.BlockPos
import net.minecraft.world.level.chunk.EmptyLevelChunk
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.BitSet
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import me.snowmii.lumina.engine.accel.streaming.RadialColumnScan
import me.snowmii.lumina.engine.accel.streaming.EnteringColumnScan
import me.snowmii.lumina.engine.accel.streaming.blockEditSections


internal fun reachabilityCullingEnabled(): Boolean =
    System.getProperty("lumina.culling.reachability", "true").toBoolean()

/** HW BLAS input: compact packed section triangles. */
data class SectionAccelBuild(val key: Long, val revision: Int, val epoch: Long)

data class SectionAccelArrays(
    val vertices: FloatArray,
    /** Packed [TriangleRecord]s, [TriangleRecord.UINTS] words per triangle, opaque prefix first. */
    val attrs: IntArray,
    val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
    /** Temporary section ownership while a full chunk column is partitioned. */
    val sourceSections: LongArray? = null,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    companion object {
        val EMPTY = SectionAccelArrays(FloatArray(0), IntArray(0), 0, 0)
    }
}

data class PreparedBlas(
    val vertices: FloatArray,
    /** Placement references; direct fallback triangles use their own index without an array. */
    val opaqueTriCount: Int,
    val geometryCounts: IntArray,
) {
    val triangleCount: Int get() = geometryCounts.sum()
    companion object { val EMPTY = PreparedBlas(FloatArray(0), 0, IntArray(0)) }
}

internal fun prepareBlas(accel: SectionAccelArrays): PreparedBlas {
    val opaqueCount = accel.opaqueTriCount
    val nonOpaqueCount = accel.nonOpaqueTriCount
    val counts = when {
        opaqueCount > 0 && nonOpaqueCount > 0 -> intArrayOf(opaqueCount, nonOpaqueCount)
        opaqueCount > 0 -> intArrayOf(opaqueCount)
        else -> intArrayOf(nonOpaqueCount)
    }
    return PreparedBlas(accel.vertices, opaqueCount, counts)
}

internal fun supersedes(
    currentSourceRevision: Long,
    currentRevision: Int,
    incomingSourceRevision: Long,
    incomingRevision: Int,
): Boolean = currentSourceRevision > incomingSourceRevision ||
    currentSourceRevision == incomingSourceRevision && currentRevision >= incomingRevision


internal data class AccelerationSelection(
    val pendingUploads: List<SectionBuildPacket>,
    val pendingRetires: List<Long>,
    val hasPendingWork: Boolean,
    /** Null keeps the last GPU snapshot while replacement topology computes. */
    val reachableSections: Set<Long>?,
)

/** Host-side HW ray scene: section mesh capture → BLAS inputs. */
class HardwareRayScene(reachabilityExecutor: Executor = ForkJoinPool.commonPool()) : AutoCloseable {
    private val cachedSections = ConcurrentHashMap<Long, HwSectionUpdate>()
    private val latestCaptureStarts = ConcurrentHashMap<Long, Long>()
    private val pendingCaptures = ConcurrentHashMap.newKeySet<Long>()
    private val publicationLock = Any()
    private val sectionColumns = SectionColumnIndex()
    private val editBatches = HashMap<Long, EditBatch>()
    private var nextEditBatch = 0L

    private class EditBatch(val id: Long) {
        val minimumSources = HashMap<Long, Long>()
        val updates = HashMap<Long, HwSectionUpdate>()
    }

    private fun discardEditBatch(key: Long) {
        val batch = editBatches[key] ?: return
        for (member in batch.minimumSources.keys) editBatches.remove(member)
        buildScheduler.releaseBuilds(batch.minimumSources.keys)
    }

    /** Called before section compilation is queued for a block edit. Keep the old scene until all faces arrive. */
    internal fun markBlockChanged(pos: BlockPos) {
        val affected = blockEditSections(pos.x, pos.y, pos.z)
        val mc = runCatching { Minecraft.getInstance() }.getOrNull()
        val camera = mc?.gameRenderer?.mainCamera()
        if (camera != null && camera.isInitialized) {
            val camPos = camera.position()
            val camKey = SectionPos.asLong(
                SectionPos.blockToSectionCoord(camPos.x),
                SectionPos.blockToSectionCoord(camPos.y),
                SectionPos.blockToSectionCoord(camPos.z)
            )
            if (camKey in affected) {
                reachability.invalidateCamera()
            }
        } else {
            reachability.invalidateCamera()
        }
        synchronized(publicationLock) {
            val keys = affected.filter { cachedSections.containsKey(it) }
            if (keys.isEmpty()) return
            val merged = EditBatch(++nextEditBatch)
            for (key in keys) {
                val previous = editBatches[key] ?: continue
                merged.minimumSources.putAll(previous.minimumSources)
                merged.updates.putAll(previous.updates)
            }
            // A newer edit can supersede one member of an already prepared, unpublished batch.
            // Carry the other members forward so the old incomplete group cannot strand them.
            for (key in keys) {
                for (member in buildScheduler.pendingBatchKeys(key)) {
                    val current = cachedSections[member] ?: continue
                    if (member !in merged.minimumSources) {
                        merged.minimumSources[member] = current.sourceRevision
                        merged.updates[member] = current
                    }
                }
            }
            for (key in keys) {
                val source = maxOf(cachedSections[key]?.sourceRevision ?: Long.MIN_VALUE,
                    latestCaptureStarts[key]?.takeUnless { it == Long.MAX_VALUE } ?: Long.MIN_VALUE)
                merged.minimumSources[key] = source
                merged.updates.remove(key)
            }
            for (key in merged.minimumSources.keys) editBatches[key] = merged
            buildScheduler.holdBuilds(merged.minimumSources.keys)
        }
    }

    internal fun <T> withStableUpdates(block: () -> T): T {
        val lockWait = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.SCENE_LOCK)
        synchronized(publicationLock) {
            lockWait.close()
            return block()
        }
    }
    private val recaptureQueue = ConcurrentLinkedQueue<Long>()
    private val queuedRecaptures = ConcurrentHashMap.newKeySet<Long>()
    private val nextRevision = AtomicInteger()
    // Production admission uses measured CPU/GPU time. Uncalibrated staging/work
    // units must not impose a second, hidden throughput limit on that allowance.
    internal val buildScheduler = AccelerationBuildScheduler(
        maxRetiresPerFrame = SceneAcceleration.MAX_BLAS_BUILDS_PER_FRAME,
        maxWorkUnitsPerFrame = Long.MAX_VALUE,
    )
    private val connectivityIndex = SectionConnectivityIndex()
    private val loadedDomainCache = LoadedSectionDomainCache()
    private val reachability = ReachabilityTracker()

    @Volatile private var revision = 0L
    @Volatile private var invalidate = false

    private var level: Any? = null
    private var cameraSection = Long.MIN_VALUE
    private var scannedRadius = -1
    private val radialScan = RadialColumnScan()
    private val pendingEnteringColumns = EnteringColumnScan()
    private val evictAffectedScratch = it.unimi.dsi.fastutil.longs.LongArrayList()
    private var emptySelection: AccelerationSelection? = null
    private var evictionRadius = -1

    /** Bumped on every published or removed section; derived data (the emitter catalog) rebuilds on change. */
    val sceneRevision: Long get() = revision

    /** Emissive cells of every captured section, see [sectionEmitters]. */
    internal fun forEachSectionEmitters(block: (sectionX: Int, sectionY: Int, sectionZ: Int, emitters: IntArray) -> Unit) {
        for (update in cachedSections.values) {
            val emitters = update.emitters
            if (emitters.isNotEmpty()) block(update.x, update.y, update.z, emitters)
        }
    }

    internal fun forEachSectionEmitterSurfaces(block: (Int, Int, Int, IntArray) -> Unit) {
        for (update in cachedSections.values) {
            if (update.emitterSurfaces.isNotEmpty()) block(update.x, update.y, update.z, update.emitterSurfaces)
        }
    }

    fun consumeInvalidate(): Boolean {
        if (!invalidate) return false
        invalidate = false
        return true
    }

    /** Capture all heights of chunk columns inside the horizontal cache radius. */
    fun wantsSection(sectionPos: SectionPos): Boolean {
        val mc = Minecraft.getInstance()
        val camera = mc.gameRenderer.mainCamera()
        val camPos = if (camera.isInitialized) {
            camera.position()
        } else {
            mc.player?.position()
        } ?: return true
        return inKeepRange(
            sectionPos.x(), sectionPos.z(),
            SectionPos.blockToSectionCoord(camPos.x),
            SectionPos.blockToSectionCoord(camPos.z),
            cacheRadius(),
        )
    }

    internal fun markUncompiled(sectionKey: Long) {
        synchronized(publicationLock) {
            val update = cachedSections[sectionKey] ?: return
            latestCaptureStarts[sectionKey] = Long.MAX_VALUE
            pendingCaptures.add(sectionKey)
            editBatches[sectionKey]?.updates?.remove(sectionKey)
            // Raster section reset/delete is not a replacement mesh. Keep the published
            // terrain and occupancy while recompilation runs; only an actual empty capture,
            // world unload, or horizon eviction may remove its BLAS.
            update.needsRebuild = true
            queueRecapture(sectionKey)
            revision++
        }
    }

    internal fun markCaptureStarted(sectionKey: Long, sourceRevision: Long) {
        synchronized(publicationLock) {
            if (!withinPublicationRange(SectionPos.x(sectionKey), SectionPos.z(sectionKey))) return
            if (cachedSections[sectionKey]?.sourceRevision?.let { it >= sourceRevision } == true) return
            latestCaptureStarts.compute(sectionKey) { _, current ->
                if (current == Long.MAX_VALUE) sourceRevision else maxOf(current ?: Long.MIN_VALUE, sourceRevision)
            }
            sectionColumns.add(sectionKey)
            editBatches[sectionKey]?.let { batch ->
                val prepared = batch.updates[sectionKey]
                if (prepared != null && prepared.sourceRevision < sourceRevision) batch.updates.remove(sectionKey)
            }
            pendingCaptures.add(sectionKey)
        }
    }

    internal fun capture(sectionPos: SectionPos, capture: SectionCapture) {
        val key = sectionPos.asLong()
        val fallbackSignature = packedTrianglesSignature(capture.fallback)
        val alreadyCurrent = synchronized(publicationLock) {
            val sourceRevision = capture.canonical.sourceRevision
            if (sourceRevision != Long.MIN_VALUE && latestCaptureStarts[key]?.let { it > sourceRevision } == true) {
                return@synchronized true
            }
            val observed = cachedSections[key] ?: return@synchronized false
            if (sourceRevision != Long.MIN_VALUE && observed.sourceRevision >= sourceRevision) {
                return@synchronized true
            }
            val identical = key !in editBatches && observed.epoch == capture.epoch &&
                observed.fallbackSignature == fallbackSignature &&
                observed.connectivity == capture.connectivity
            if (identical) {
                observed.sourceRevision = maxOf(observed.sourceRevision, capture.canonical.sourceRevision)
                observed.needsRebuild = false
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
            }
            identical
        }
        if (alreadyCurrent) return

        val captureRevision = nextRevision.incrementAndGet()
        // BLAS geometry lives entirely in fallback (canonical already expanded+merged there).
        // Publishing placements again would double-emit every baked quad.
        val blasGeometry = SectionGeometry.EMPTY
        val accel = packHwSectionAccel(capture.fallback)
        val update = HwSectionUpdate(
            capture.epoch,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            blasGeometry, capture.connectivity, fallbackSignature,
            accel,
            capture.canonical.sourceRevision, captureRevision,
        )
        val buildRevision = nextRevision.incrementAndGet()
        val packet = prepareSectionPacket(
            update, sectionPos.x(), sectionPos.y(), sectionPos.z(),
            buildRevision, capture.epoch,
        )
        update.selectedBuild = SelectedSectionBuild(null, packet)

        val published = synchronized(publicationLock) {
            if (!withinPublicationRange(update.x, update.z)) return@synchronized false
            if (update.sourceRevision != Long.MIN_VALUE &&
                latestCaptureStarts[key]?.let { it > update.sourceRevision } == true
            ) return@synchronized false
            val batch = editBatches[key]
            if (batch != null) {
                if (update.sourceRevision <= batch.minimumSources.getValue(key)) return@synchronized false
                batch.updates[key] = update
                if (batch.updates.size != batch.minimumSources.size) return@synchronized false
                return@synchronized GeometryStore.withCurrentEpoch(capture.epoch) {
                    if (batch.updates.values.any { it.epoch != capture.epoch }) return@withCurrentEpoch false
                    for ((sectionKey, replacement) in batch.updates) {
                        cachedSections.put(sectionKey, replacement)
                        sectionColumns.add(sectionKey)
                        connectivityIndex.put(sectionKey, replacement.connectivity)
                        reachability.onSectionPublished(sectionKey)
                        val batchedPacket = checkNotNull(replacement.selectedBuild).packet.copy(
                            publicationBatch = batch.id, publicationBatchSize = batch.updates.size,
                            revision = nextRevision.incrementAndGet(),
                        )
                        replacement.selectedBuild = SelectedSectionBuild(null, batchedPacket)
                        buildScheduler.offerBuild(batchedPacket)
                        pendingCaptures.remove(sectionKey)
                        queuedRecaptures.remove(sectionKey)
                        editBatches.remove(sectionKey)
                    }
                    buildScheduler.releaseBuilds(batch.minimumSources.keys)
                    revision++
                    true
                } ?: false
            }
            val accepted = GeometryStore.withCurrentEpoch(capture.epoch) {
                var changed = false
                cachedSections.compute(key) { _, current ->
                    if (current != null && supersedes(
                        current.sourceRevision, current.revision, update.sourceRevision, captureRevision,
                    )) return@compute current
                    connectivityIndex.put(key, update.connectivity)
                    reachability.onSectionPublished(key)
                    changed = true
                    update
                }
                changed
            } ?: false
            if (accepted) {
                sectionColumns.add(key)
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
                buildScheduler.offerBuild(packet)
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
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD_RECAPTURE).use {
            drainRecaptures(currentLevel)
        }

        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        val cRadius = cacheRadius()
        val newCameraSection = SectionPos.asLong(cameraX, 0, cameraZ)
        val previousCameraSection = cameraSection
        val cameraMoved = previousCameraSection != newCameraSection

        synchronized(publicationLock) {
            cameraSection = newCameraSection
            if (cameraMoved || evictionRadius != cRadius) {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD_EVICT).use {
                    evictOutsideKeepRange(cameraX, cameraZ, cRadius)
                }
                evictionRadius = cRadius
            }
        }

        if (cameraMoved || radius != scannedRadius) {
            val previous = previousCameraSection
            if (previous != Long.MIN_VALUE && radius == scannedRadius &&
                kotlin.math.abs(cameraX - SectionPos.x(previous)) <= 1 &&
                kotlin.math.abs(cameraZ - SectionPos.z(previous)) <= 1
            ) {
                val previousX = SectionPos.x(previous)
                val previousZ = SectionPos.z(previous)
                pendingEnteringColumns.move(previousX, previousZ, cameraX, cameraZ, radius)
            } else {
                pendingEnteringColumns.clear()
                radialScan.reset(cameraX, cameraZ, radius)
            }
            scannedRadius = radius
        }

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD_SCAN).use {
            pendingEnteringColumns.drain(4) { sx, sz ->
                for (sy in currentLevel.minSectionY until currentLevel.maxSectionY) {
                    checkOrQueueSection(currentLevel, sx, sy, sz)
                }
            }

            if (pendingEnteringColumns.isEmpty) {
                radialScan.drain(2) { sx, sz ->
                    if (inKeepRange(sx, sz, cameraX, cameraZ, radius)) {
                        for (sy in currentLevel.minSectionY until currentLevel.maxSectionY) {
                            checkOrQueueSection(currentLevel, sx, sy, sz)
                        }
                    }
                }
            }
        }

        return false
    }

    internal fun evictOutsideKeepRange(cameraX: Int, cameraZ: Int, radius: Int) {
        synchronized(publicationLock) {
            evictAffectedScratch.clear()
            sectionColumns.evict(cameraX, cameraZ, radius) { key ->
                if (cachedSections.remove(key) != null) {
                    evictAffectedScratch.add(key)
                    connectivityIndex.remove(key)
                }
                latestCaptureStarts.remove(key)
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
            }
            for (i in 0 until evictAffectedScratch.size) {
                val key = evictAffectedScratch.getLong(i)
                discardEditBatch(key)
                buildScheduler.offerRetire(key)
            }
            if (!evictAffectedScratch.isEmpty) {
                revision++
            }
        }
    }

    fun onLevelChange(newLevel: net.minecraft.client.multiplayer.ClientLevel?) {
        synchronized(publicationLock) {
            clearSceneState()
            level = newLevel
        }
    }

    /** Clears CPU-side scene state and requests GPU acceleration invalidation. Returns true when state was live. */
    private fun clearSceneState(): Boolean {
        val hadWorld = level != null || cachedSections.isNotEmpty()
        level = null
        cameraSection = Long.MIN_VALUE
        cachedSections.clear()
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        pendingEnteringColumns.clear()
        buildScheduler.clear()
        invalidate = true
        revision++
        return hadWorld
    }

    internal fun accelerationSelection(
        cameraX: Int,
        cameraY: Int,
        cameraZ: Int,
        currentResidentKeys: Set<Long> = emptySet(),
        isResidentUpToDate: (key: Long, revision: Int) -> Boolean = { _, _ -> false },
        availableTransientBytes: Long = Long.MAX_VALUE,
        currentEpoch: Long = GeometryStore.epoch(),
        triangleAllowance: Int = SceneAcceleration.MAX_BLAS_TRIANGLES_PER_FRAME,
    ): AccelerationSelection {
        val radius = LuminaConfig.accelSectionRadius
        val cameraKey = SectionPos.asLong(cameraX, cameraY, cameraZ)
        val cameraPosition = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val currentLevel = level as? net.minecraft.client.multiplayer.ClientLevel
        val reachabilityEnabled = reachabilityCullingEnabled()
        val airReachability = currentLevel?.takeIf { reachabilityEnabled }?.let { lvl ->
            val chunks = lvl.chunkSource
            val domain = loadedDomainCache.get(
                lvl, (chunks as LoadedChunkRevision).`lumina$getLoadedChunksRevision`(), cameraKey, radius,
                lvl.minSectionY until lvl.maxSectionY, chunks::hasChunk,
            )
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_REACHABILITY).use {
                reachability.view(lvl, cameraPosition.x, cameraPosition.y, cameraPosition.z, cameraKey, domain, connectivityIndex)
            }
        }
        val topologyReady = !reachabilityEnabled || currentLevel == null || airReachability != null
        val reachable = airReachability?.sections
        val airDistances = airReachability?.distances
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
            airDistances = airDistances,
            topologyReady = topologyReady,
            triangleAllowance = triangleAllowance,
        )
        if (topologyReady && !buildScheduler.hasPendingWork() && schedule === FrameSchedule.EMPTY) {
            emptySelection?.takeIf { it.reachableSections === reachable }?.let { return it }
        }
        val selection = AccelerationSelection(
            pendingUploads = schedule.builds,
            pendingRetires = schedule.retires,
            hasPendingWork = !topologyReady || buildScheduler.hasPendingWork(),
            reachableSections = reachable,
        )
        if (!selection.hasPendingWork) emptySelection = selection
        return selection
    }

    private fun clearReachabilityState() {
        connectivityIndex.clear()
        reachability.clear()
        loadedDomainCache.clear()
        radialScan.clear()
        scannedRadius = -1
        emptySelection = null
    }

    /** Drop captures when model/atlas epoch changes; old captures must never cross epochs. */
    fun invalidateGeometryEpoch() {
        cachedSections.clear()
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        buildScheduler.clear()
        invalidate = true
        revision++
    }

    fun releaseCpuAfterAccel(accelerated: Collection<SectionAccelBuild>) {
        buildScheduler.acknowledgeBuilds(accelerated)
        for (built in accelerated) {
            if (buildScheduler.getPendingBuild(built.key) != null) continue
            val update = cachedSections[built.key] ?: continue
            if (update.epoch == built.epoch && update.revision <= built.revision) {
                update.uploadPending = false
                update.selectedBuild = null
            }
        }
    }

    fun requestRecapture(culledKeys: Collection<Long>) {
        buildScheduler.acknowledgeRetires(culledKeys)
        for (key in culledKeys) {
            // Sections retain CPU geometry. Reuse it when reachability returns,
            // preserving any newer packet published while this retirement was in flight.
            if (buildScheduler.getPendingBuild(key) != null) continue
            val update = cachedSections[key] ?: continue
            val packet = update.selectedBuild?.packet ?: prepareSectionPacket(
                update, update.x, update.y, update.z,
                nextRevision.incrementAndGet(), update.epoch,
            )
            if (packet.prepared.triangleCount > 0) buildScheduler.offerBuild(packet.copy(publicationBatch = 0L, publicationBatchSize = 1))
        }
    }

    fun refreshAccelRadius() {
        Minecraft.getInstance().level ?: return
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        pendingEnteringColumns.clear()
        radialScan.reset(cameraX, cameraZ, radius)
        scannedRadius = radius
    }

    override fun close() {
        cachedSections.clear()
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        buildScheduler.clear()
        level = null
        cameraSection = Long.MIN_VALUE
        invalidate = true
        revision++
    }

    private fun keepRadius(): Int = LuminaConfig.accelSectionRadius
    private fun cacheRadius(): Int = keepRadius() + 4

    /** Called under publicationLock; late workers cannot reintroduce evicted horizon sections. */
    private fun withinPublicationRange(sectionX: Int, sectionZ: Int): Boolean =
        cameraSection == Long.MIN_VALUE || inKeepRange(sectionX, sectionZ,
            SectionPos.x(cameraSection), SectionPos.z(cameraSection), cacheRadius())

    private fun cacheEmptySection(sx: Int, sy: Int, sz: Int) {
        val key = SectionPos.asLong(sx, sy, sz)
        val captureRevision = nextRevision.incrementAndGet()
        val epoch = GeometryStore.epoch()
        val update = HwSectionUpdate(
            epoch = epoch,
            x = sx, y = sy, z = sz,
            geometry = SectionGeometry.EMPTY,
            connectivity = FULL_FACE_CONNECTIVITY,
            fallbackSignature = PackedTrianglesSignature(0, 0, 0),
            accel = SectionAccelArrays.EMPTY,
            sourceRevision = Long.MIN_VALUE,
            revision = captureRevision,
            uploadPending = false,
        )
        synchronized(publicationLock) {
            if (cachedSections.putIfAbsent(key, update) == null) {
                sectionColumns.add(key)
                revision++
            }
            queuedRecaptures.remove(key)
        }
    }

    private fun checkOrQueueSection(
        level: net.minecraft.client.multiplayer.ClientLevel,
        sx: Int, sy: Int, sz: Int,
    ) {
        val key = SectionPos.asLong(sx, sy, sz)
        val cached = cachedSections[key]
        if (cached != null) {
            if (cached.accel.triangleCount > 0 && buildScheduler.getPendingBuild(key) == null) {
                val packet = cached.selectedBuild?.packet ?: prepareSectionPacket(
                    cached, sx, sy, sz,
                    nextRevision.incrementAndGet(), cached.epoch,
                )
                if (packet.prepared.triangleCount > 0) {
                    buildScheduler.offerBuild(packet.copy(publicationBatch = 0L, publicationBatchSize = 1))
                    revision++
                }
            }
            return
        }

        if (level.isOutsideBuildHeight(SectionPos.sectionToBlockCoord(sy)) ||
            sy < level.minSectionY || sy >= level.maxSectionY) {
            return
        }

        if (!level.chunkSource.hasChunk(sx, sz)) {
            return
        }

        val chunk = level.getChunk(sx, sz)
        if (chunk is EmptyLevelChunk) {
            return
        }
        val sectionIndex = chunk.getSectionIndexFromSectionY(sy)
        val sections = chunk.sections
        if (sectionIndex in sections.indices) {
            val levelSection = sections[sectionIndex]
            if (levelSection.hasOnlyAir()) {
                cacheEmptySection(sx, sy, sz)
                return
            }
        }

        val viewArea = Minecraft.getInstance().levelRenderer.viewArea()
        val renderSection = (viewArea as? me.snowmii.lumina.mixin.ViewAreaAccessor)?.`lumina$getRenderSection`(key)
        if (renderSection != null) {
            val mesh = renderSection.sectionMesh.get()
            if (mesh == CompiledSectionMesh.UNCOMPILED) {
                return
            }
        }

        queueRecapture(key)
    }

    private fun inKeepRange(
        x: Int, z: Int,
        cameraX: Int, cameraZ: Int,
        radius: Int,
    ): Boolean =
        kotlin.math.abs(x - cameraX) <= radius &&
            kotlin.math.abs(z - cameraZ) <= radius

    private fun queueRecapture(sectionKey: Long) {
        if (!queuedRecaptures.add(sectionKey)) return
        recaptureQueue += sectionKey
    }

    private fun drainRecaptures(level: net.minecraft.client.multiplayer.ClientLevel) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        val budget = 1
        var submitted = 0
        while (submitted < budget) {
            val key = recaptureQueue.poll() ?: break
            queuedRecaptures.remove(key)
            val x = SectionPos.x(key)
            val y = SectionPos.y(key)
            val z = SectionPos.z(key)
            if (!inKeepRange(x, z, cameraX, cameraZ, radius)) continue
            if (cachedSections[key]?.needsRebuild == false) continue
            if (level.isOutsideBuildHeight(SectionPos.sectionToBlockCoord(y)) || y < level.minSectionY || y >= level.maxSectionY) continue
            if (!level.chunkSource.hasChunk(x, z)) continue
            level.setSectionRangeDirty(x, y, z, x, y, z)
            submitted++
        }
    }

    private fun prepareSectionPacket(
        update: HwSectionUpdate?,
        sectionX: Int,
        sectionY: Int,
        sectionZ: Int,
        revision: Int,
        epoch: Long,
        accel: SectionAccelArrays = update?.accel ?: SectionAccelArrays.EMPTY,
    ): SectionBuildPacket {
        val key = SectionPos.asLong(sectionX, sectionY, sectionZ)
        val emptyBounds = computeSectionDebugBounds(sectionX, sectionY, sectionZ, 0)
        fun emptyPacket() = SectionBuildPacket(
            key = key,
            epoch = epoch,
            sectionX = sectionX,
            sectionY = sectionY,
            sectionZ = sectionZ,
            accel = SectionAccelArrays.EMPTY,
            prepared = PreparedBlas.EMPTY,
            sourceRevision = revision.toLong(),
            geometry = SectionGeometry.EMPTY,
            revision = revision,
            sizing = BlasSizing.EMPTY,
            cost = AccelerationBuildCost.EMPTY,
            debugBounds = emptyBounds,
        )
        if (update == null || update.epoch != epoch) return emptyPacket()

        val prepared = prepareBlas(accel)
        if (prepared.triangleCount == 0) return emptyPacket()

        val opacity = OpacityMicromapData.bake(prepared, accel,
            me.snowmii.lumina.engine.material.AtlasAlphaMask.current)
        val sizing = BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount, opacity = opacity)
        val cost = BlasSizer.computeCost(
            prepared, accel.attrs.size, sizing, opacity = opacity,
        )
        return SectionBuildPacket(
            key = key,
            epoch = epoch,
            sectionX = sectionX,
            sectionY = sectionY,
            sectionZ = sectionZ,
            accel = accel,
            prepared = prepared,
            sourceRevision = revision.toLong(),
            geometry = update.geometry,
            revision = revision,
            sizing = sizing,
            cost = cost,
            opacity = opacity,
            debugBounds = computeSectionDebugBounds(
                sectionX, sectionY, sectionZ, prepared.triangleCount, prepared.vertices,
            ),
        )
    }

    private class HwSectionUpdate(
        val epoch: Long,
        val x: Int,
        val y: Int,
        val z: Int,
        val geometry: SectionGeometry,
        @Volatile var connectivity: Long,
        val fallbackSignature: PackedTrianglesSignature,
        val accel: SectionAccelArrays,
        var sourceRevision: Long,
        val revision: Int,
        var uploadPending: Boolean = true,
    ) {
        val key: Long get() = SectionPos.asLong(x, y, z)
        @Volatile var selectedBuild: SelectedSectionBuild? = null
        @Volatile var needsRebuild = false
        // Computed where the update is built (capture workers), not when the light catalog rebuilds.
        val emitters: IntArray = sectionEmitters(accel)
        val emitterSurfaces: IntArray = sectionEmitterSurfaces(accel)
    }

    private class SelectedSectionBuild(val retained: BitSet?, val packet: SectionBuildPacket)
}

// ponytail: compact hashes avoid retaining fallback CPU triangles; use a full digest if collisions ever reproduce.
internal data class PackedTrianglesSignature(val count: Int, val dataHash: Int, val metaHash: Int)

internal fun packedTrianglesSignature(triangles: PackedTriangles) = PackedTrianglesSignature(
    triangles.count,
    triangles.posUvLight.contentHashCode(),
    triangles.meta.contentHashCode(),
)

/**
 * Emissive cells of a section for learned light sampling: eight ints per cell,
 * `cell | level << 12` (cell = x + 16 y + 256 z, level 1..15) and the emissive bounds inside the cell in
 * 1/16 block (5 bits each: min xyz, max xyz). Then six proxy words: UV centre/extent (float bits),
 * encoded emission and packed tint of the largest emissive triangle. A triangle belongs to the cell behind its face.
 */
internal fun sectionEmitters(accel: SectionAccelArrays): IntArray {
    var levels: IntArray? = null
    var bounds: IntArray? = null
    var proxy: IntArray? = null
    var proxyAreas: FloatArray? = null
    val v = accel.vertices
    for (t in 0..<accel.triangleCount) {
        val emission = Float.fromBits(accel.attrs[t * TriangleRecord.UINTS + 7])
        if (emission == 0f || !emission.isFinite()) continue
        val b = t * 9
        val e1x = v[b + 3] - v[b]; val e1y = v[b + 4] - v[b + 1]; val e1z = v[b + 5] - v[b + 2]
        val e2x = v[b + 6] - v[b]; val e2y = v[b + 7] - v[b + 1]; val e2z = v[b + 8] - v[b + 2]
        val nx = e1y * e2z - e1z * e2y; val ny = e1z * e2x - e1x * e2z; val nz = e1x * e2y - e1y * e2x
        val cell = emitterCell(v, b)
        if (cell < 0) continue
        val cx = cell and 15; val cy = (cell shr 4) and 15; val cz = cell shr 8
        val levelArray = levels ?: IntArray(4096).also { levels = it }
        val boundsArray = bounds ?: IntArray(4096 * 6).also { bounds = it }
        val proxyArray = proxy ?: IntArray(4096 * 6).also { proxy = it }
        val areas = proxyAreas ?: FloatArray(4096).also { proxyAreas = it }
        val area = sqrt(nx * nx + ny * ny + nz * nz)
        if (area > areas[cell]) {
            areas[cell] = area
            val attr = t * TriangleRecord.UINTS
            for (axis in 0..1) {
                val a = Float.fromBits(accel.attrs[attr + axis])
                val bUv = Float.fromBits(accel.attrs[attr + 2 + axis])
                val c = Float.fromBits(accel.attrs[attr + 4 + axis])
                val lo = minOf(a, bUv, c)
                val hi = maxOf(a, bUv, c)
                proxyArray[cell * 6 + axis] = ((lo + hi) * 0.5f).toRawBits()
                proxyArray[cell * 6 + 2 + axis] = (hi - lo).toRawBits()
            }
            proxyArray[cell * 6 + 4] = emission.toRawBits() // includes the existing small-emitter boost
            proxyArray[cell * 6 + 5] = accel.attrs[attr + 11]
        }
        if (levelArray[cell] == 0) {
            boundsArray.fill(16, cell * 6, cell * 6 + 3)
            boundsArray.fill(0, cell * 6 + 3, cell * 6 + 6)
        }
        levelArray[cell] = maxOf(levelArray[cell], (abs(emission) * 15f).roundToInt().coerceIn(1, 15))
        for (vertex in 0..2) for (axis in 0..2) {
            val origin = when (axis) { 0 -> cx; 1 -> cy; else -> cz }
            val local = (v[b + vertex * 3 + axis] - origin) * 16f
            val lo = cell * 6 + axis
            boundsArray[lo] = minOf(boundsArray[lo], floor(local).toInt().coerceIn(0, 16))
            boundsArray[lo + 3] = maxOf(boundsArray[lo + 3], ceil(local).toInt().coerceIn(0, 16))
        }
    }
    val levelArray = levels ?: return EMPTY_EMITTERS
    val boundsArray = checkNotNull(bounds)
    val out = IntArray(levelArray.count { it > 0 } * 8)
    var i = 0
    for (cell in 0..<4096) {
        if (levelArray[cell] == 0) continue
        out[i++] = cell or (levelArray[cell] shl 12)
        var packed = 0
        for (k in 0..5) packed = packed or (boundsArray[cell * 6 + k] shl (5 * k))
        out[i++] = packed
        checkNotNull(proxy).copyInto(out, i, cell * 6, cell * 6 + 6)
        i += 6
    }
    return out
}

private val EMPTY_EMITTERS = IntArray(0)

/** Section-local cell just behind triangle `b / 9`'s face (the block it belongs to), or -1 outside the section. */
internal fun emitterCell(v: FloatArray, b: Int): Int {
    val e1x = v[b + 3] - v[b]; val e1y = v[b + 4] - v[b + 1]; val e1z = v[b + 5] - v[b + 2]
    val e2x = v[b + 6] - v[b]; val e2y = v[b + 7] - v[b + 1]; val e2z = v[b + 8] - v[b + 2]
    val nx = e1y * e2z - e1z * e2y; val ny = e1z * e2x - e1x * e2z; val nz = e1x * e2y - e1y * e2x
    val length = sqrt(nx * nx + ny * ny + nz * nz)
    if (!(length > 1.0e-6f)) return -1
    val cx = floor((v[b] + v[b + 3] + v[b + 6]) / 3f - nx / length * 0.01f).toInt()
    val cy = floor((v[b + 1] + v[b + 4] + v[b + 7]) / 3f - ny / length * 0.01f).toInt()
    val cz = floor((v[b + 2] + v[b + 5] + v[b + 8]) / 3f - nz / length * 0.01f).toInt()
    if (cx !in 0..15 || cy !in 0..15 || cz !in 0..15) return -1
    return cx + cy * 16 + cz * 256
}

/** A full cube's surface in blocks^2: the flux reference for [compensateSmallEmitters]. */
private const val FULL_BLOCK_AREA = 6f
internal const val MAX_EMITTER_BOOST = 16f

/**
 * Radiance is per area, so a torch or lantern (a few % of a block's surface) lit the world far less than a
 * glowstone of nearly the same light level. Emitters that are not full cubes get their ray-hit emission scaled
 * by full-cube area / their emissive bounding-box area (capped), so a light level carries roughly the same
 * flux whatever the model. Full cubes (every emissive face on the cell boundary, culled faces or not) keep 1.
 * PBR-atlas emission (negative level: the shader reads the texel) is left as is.
 */
internal fun compensateSmallEmitters(vertices: FloatArray, attrs: IntArray, triangleCount: Int) {
    var bounds: FloatArray? = null // per cell: min xyz, max xyz (block units), +inf when unused
    var partial: java.util.BitSet? = null
    val cells = IntArray(triangleCount) { -1 }
    for (t in 0..<triangleCount) {
        val emission = Float.fromBits(attrs[t * TriangleRecord.UINTS + 7])
        if (!(emission > 0f)) continue
        val b = t * 9
        val cell = emitterCell(vertices, b)
        if (cell < 0) continue
        cells[t] = cell
        val box = bounds ?: FloatArray(4096 * 6) { if (it % 6 < 3) Float.POSITIVE_INFINITY else Float.NEGATIVE_INFINITY }
            .also { bounds = it }
        val flags = partial ?: java.util.BitSet(4096).also { partial = it }
        var onBoundary = false
        for (axis in 0..2) {
            val a = vertices[b + axis]
            if (vertices[b + 3 + axis] == a && vertices[b + 6 + axis] == a && abs(a - a.roundToInt()) < 1.0e-3f) onBoundary = true
        }
        if (!onBoundary) flags.set(cell)
        for (vertex in 0..2) for (axis in 0..2) {
            val value = vertices[b + vertex * 3 + axis]
            box[cell * 6 + axis] = minOf(box[cell * 6 + axis], value)
            box[cell * 6 + 3 + axis] = maxOf(box[cell * 6 + 3 + axis], value)
        }
    }
    val flags = partial ?: return
    val box = checkNotNull(bounds)
    for (t in 0..<triangleCount) {
        val cell = cells[t]
        if (cell < 0 || !flags[cell]) continue
        val w = box[cell * 6 + 3] - box[cell * 6]
        val h = box[cell * 6 + 4] - box[cell * 6 + 1]
        val d = box[cell * 6 + 5] - box[cell * 6 + 2]
        val area = 2f * (w * h + h * d + w * d)
        val boost = (FULL_BLOCK_AREA / maxOf(area, 1.0e-3f)).coerceIn(1f, MAX_EMITTER_BOOST)
        val index = t * TriangleRecord.UINTS + 7
        attrs[index] = (Float.fromBits(attrs[index]) * boost).toRawBits()
    }
}

/** Expand packed section tris into section-local BLAS verts + non-opaque attrs. */
internal fun packHwSectionAccel(packed: PackedTriangles): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0
    var nonOpaqueCount = 0
    for (i in 0..<packed.count) {
        if (PackedTriangles.opaque(packed.meta[i])) opaqueCount++ else nonOpaqueCount++
    }
    val vertices = FloatArray((opaqueCount + nonOpaqueCount) * 9)
    val attrs = IntArray((opaqueCount + nonOpaqueCount) * TriangleRecord.UINTS)
    val normal = FloatArray(3)
    var opaqueIndex = 0
    var nonOpaqueIndex = opaqueCount
    for (i in 0..<packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val d = packed.posUvLight
        val meta = packed.meta[i]
        val opaque = PackedTriangles.opaque(meta)
        val out = if (opaque) opaqueIndex++ else nonOpaqueIndex++
        System.arraycopy(d, base, vertices, out * 9, 9)
        TriangleRecord.geometricNormal(
            d[base], d[base + 1], d[base + 2],
            d[base + 3], d[base + 4], d[base + 5],
            d[base + 6], d[base + 7], d[base + 8],
            normal,
        )
        TriangleRecord.write(
            attrs,
            out * TriangleRecord.UINTS,
            TriangleRecord.layerOf(PackedTriangles.translucent(meta), PackedTriangles.cutout(meta)),
            d[base + 9], d[base + 10],
            d[base + 11], d[base + 12],
            d[base + 13], d[base + 14],
            normal[0], normal[1], normal[2],
            emissionLevel = d[base + 15],
            tintR = d[base + 16], tintG = d[base + 17], tintB = d[base + 18],
        )
    }
    compensateSmallEmitters(vertices, attrs, opaqueCount + nonOpaqueCount)
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.geometry.GeometryCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.level.chunk.LevelChunk
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

data class SectionAccelArrays(
    val vertices: FloatArray, val attrs: IntArray, val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    fun mayContainGlass(): Boolean {
        if (attrs.isEmpty()) return true
        for (t in opaqueTriCount until triangleCount) {
            if (attrs[t * TriangleRecord.UINTS + 6] and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_TRANSLUCENT) return true
        }
        return false
    }
    companion object { val EMPTY = SectionAccelArrays(FloatArray(0), IntArray(0), 0, 0) }
}

data class PreparedBlas(val vertices: FloatArray, val opaqueTriCount: Int, val geometryCounts: IntArray) {
    val triangleCount: Int get() = geometryCounts.sum()
    companion object { val EMPTY = PreparedBlas(FloatArray(0), 0, IntArray(0)) }
}

internal fun prepareBlas(accel: SectionAccelArrays): PreparedBlas {
    val counts = when {
        accel.opaqueTriCount > 0 && accel.nonOpaqueTriCount > 0 -> intArrayOf(accel.opaqueTriCount, accel.nonOpaqueTriCount)
        accel.opaqueTriCount > 0 -> intArrayOf(accel.opaqueTriCount)
        else -> intArrayOf(accel.nonOpaqueTriCount)
    }
    return PreparedBlas(accel.vertices, accel.opaqueTriCount, counts)
}

data class SectionIdentity(val key: Long, val incarnation: Long)

/**
 * Chunk-cache change feed. The revision moves when the loaded window itself moves or resizes and
 * forces a full column scan; single column loads and drops arrive through [`lumina$takeChangedColumns`]
 * as [columnKey] values. An overflowing column queue also moves the revision.
 */
interface LoadedChunkRevision {
    fun `lumina$getLoadedChunksRevision`(): Long
    fun `lumina$takeChangedColumns`(): LongArray
}

fun columnKey(x: Int, z: Int): Long = (x.toLong() shl 32) or (z.toLong() and 0xFFFFFFFFL)
private fun columnX(column: Long): Int = (column shr 32).toInt()
private fun columnZ(column: Long): Int = column.toInt()

private const val PRESSURE_EVICT_FRAMES = 30
private const val PRESSURE_EVICTIONS = 256
private const val RECENTLY_QUERIED_FRAMES = 240

internal enum class OnDemandSectionState { PROXY, REQUESTED, READY_TO_BUILD, BUILT, EMPTY_MESH }

class HardwareRayScene : AutoCloseable {
    private class Entry(val identity: SectionIdentity, var state: OnDemandSectionState) {
        var sourceRevision = Long.MIN_VALUE
        var editRevision = Long.MIN_VALUE
        var packet: SectionBuildPacket? = null
        var queriedFrame = 0L
        var resident = false
        var pendingLights: IntArray? = null
    }

    private val lock = Any()
    private val sections = it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Entry>()
    private val editRevisions = HashMap<Long, Long>()
    private val pendingEdits = HashSet<Long>()
    private val editedRetires = HashSet<SectionIdentity>()
    private val landedEdits = ArrayList<Long>()
    private val occupancyChecks = HashSet<Long>()
    private val proxyKeys = LinkedHashSet<Long>()
    private val buildKeys = LinkedHashSet<Long>()
    private val requestKeys = LinkedHashSet<Long>()
    private val columns = it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<LevelChunk>()
    private val retires = LinkedHashSet<SectionIdentity>()
    private val starts = HashMap<Long, Pair<SectionIdentity, Long>>()
    private val emissive = HashMap<Long, IntArray>()
    private var nextIncarnation = 0L
    private var nextRevision = 0
    private var frame = 0L
    private var level: ClientLevel? = null
    private var cameraSection = Long.MIN_VALUE
    private var scannedRadius = -1
    private var loadedRevision = Long.MIN_VALUE
    private var invalidate = false
    private var memoryPressure = false
    private var pressureEvictFrame = Long.MIN_VALUE / 2
    @Volatile private var revision = 0L
    @Volatile var emissiveRevision = 0L; private set
    val sceneRevision: Long get() = revision

    internal fun <T> withStableUpdates(block: () -> T): T = synchronized(lock, block)

    internal fun forEachSectionNeeAtTriangles(consume: (Int, Int, Int, IntArray) -> Unit) = synchronized(lock) {
        emissive.forEach { (key, words) -> consume(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), words) }
    }

    private fun removeEmissive(key: Long) {
        if (emissive.remove(key) != null) { emissiveRevision++; revision++ }
    }

    private fun retire(entry: Entry) {
        retires.add(entry.identity)
        removeEmissive(entry.identity.key)
    }

    internal fun registerNonAir(key: Long) = synchronized(lock) {
        if (!sections.containsKey(key)) {
            sections[key] = Entry(SectionIdentity(key, ++nextIncarnation), OnDemandSectionState.PROXY).also {
                it.editRevision = editRevisions.remove(key) ?: Long.MIN_VALUE
            }
            proxyKeys.add(key)
            revision++
        }
    }

    internal fun sectionState(key: Long): OnDemandSectionState? = synchronized(lock) { sections[key]?.state }

    /** Stands in for vanilla's "player section compiled" check while raster meshing is off. */
    fun isSectionTraceable(level: ClientLevel, pos: BlockPos): Boolean {
        val cx = SectionPos.blockToSectionCoord(pos.x)
        val cz = SectionPos.blockToSectionCoord(pos.z)
        if (!level.chunkSource.hasChunk(cx, cz)) return false
        val chunk = level.getChunk(cx, cz)
        if (chunk is EmptyLevelChunk) return false
        val index = chunk.getSectionIndex(pos.y)
        if (index !in chunk.sections.indices || chunk.sections[index].hasOnlyAir()) return true
        return when (sectionState(SectionPos.asLong(pos))) {
            OnDemandSectionState.BUILT, OnDemandSectionState.EMPTY_MESH -> true
            else -> false
        }
    }

    internal fun pendingProxies(): List<SectionIdentity> = synchronized(lock) {
        proxyKeys.mapNotNull { sections[it]?.identity }
    }
    internal fun pendingRetires(): List<SectionIdentity> = synchronized(lock) { retires.toList() }
    internal fun pendingBuilds(): List<SectionBuildPacket> = synchronized(lock) {
        buildKeys.asSequence().mapNotNull { sections[it]?.packet }
            .take(SceneAcceleration.MAX_BLAS_BUILDS_PER_FRAME * 2).toList()
    }
    internal fun acknowledgeProxies(ids: List<SectionIdentity>) = synchronized(lock) {
        ids.forEach { id -> if (sections[id.key]?.identity == id) proxyKeys.remove(id.key) }
    }
    internal fun acknowledgeRetires(ids: List<SectionIdentity>) = synchronized(lock) {
        ids.forEach { id ->
            retires.remove(id)
            if (editedRetires.remove(id)) landedEdits.add(id.key)
            val entry = sections[id.key]
            if (entry?.identity == id && entry.state == OnDemandSectionState.EMPTY_MESH) {
                removeEmissive(id.key)
                landEdit(id.key)
            }
        }
    }

    private fun landEdit(key: Long) {
        if (pendingEdits.remove(key)) landedEdits.add(key)
    }

    /** Sections whose edited geometry and emitters reached the TLAS since the last call. */
    internal fun takeLandedEdits(): List<Long> = synchronized(lock) {
        if (landedEdits.isEmpty()) emptyList() else ArrayList(landedEdits).also { landedEdits.clear() }
    }
    internal fun acknowledgeBuilds(packets: List<SectionBuildPacket>) = synchronized(lock) {
        packets.forEach { packet ->
            val entry = sections[packet.key]
            if (entry?.identity == SectionIdentity(packet.key, packet.incarnation) && entry.packet === packet) {
                entry.state = OnDemandSectionState.BUILT
                entry.packet = null
                entry.resident = true
                entry.queriedFrame = frame
                val lights = entry.pendingLights
                if (lights != null) {
                    if (lights.isEmpty()) removeEmissive(packet.key) else { emissive[packet.key] = lights; emissiveRevision++; revision++ }
                    entry.pendingLights = null
                }
                proxyKeys.remove(packet.key)
                buildKeys.remove(packet.key)
                landEdit(packet.key)
                revision++
            }
        }
    }
    internal fun markRayRequested(ids: List<SectionIdentity>) = synchronized(lock) {
        ids.forEach { id ->
            val entry = sections[id.key]
            if (entry?.identity == id && entry.state == OnDemandSectionState.PROXY) {
                request(entry)
            } else if (entry?.identity == id) {
                entry.queriedFrame = frame
            }
        }
    }

    private fun request(entry: Entry) {
        entry.state = OnDemandSectionState.REQUESTED
        requestKeys.add(entry.identity.key)
    }

    /** Records a mesh compile of [key] at [sourceRevision]; returns whether the compile should capture geometry. */
    internal fun markCaptureStarted(key: Long, sourceRevision: Long, lightEngine: net.minecraft.world.level.lighting.LevelLightEngine? = null): Boolean = synchronized(lock) {
        if (lightEngine != null && level?.lightEngine !== lightEngine) return@synchronized false
        val entry = sections[key] ?: return@synchronized false
        if (entry.state == OnDemandSectionState.PROXY || entry.state == OnDemandSectionState.EMPTY_MESH) return@synchronized false
        if (sourceRevision > entry.editRevision && sourceRevision > entry.sourceRevision) {
            entry.sourceRevision = sourceRevision
            starts[key] = entry.identity to sourceRevision
        }
        true
    }

    internal fun capture(pos: SectionPos, capture: SectionCapture) {
        val key = pos.asLong()
        if (capture.epoch != GeometryStore.epoch()) return
        val accel = packHwSectionAccel(capture.fallback)
        val lights = me.snowmii.lumina.engine.gi.sectionNeeAtTriangles(accel)
        val prepared = prepareBlas(accel)
        val opacity = if (accel.triangleCount == 0 || !BlasSizer.micromapsEnabled) OpacityMicromapData.EMPTY
            else OpacityMicromapData.bake(prepared, accel, AtlasAlphaMask.current)
        val sizing = if (accel.triangleCount == 0) BlasSizing.EMPTY
            else BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount, opacity)
        synchronized(lock) {
            val start = starts[key] ?: return
            val identity = start.first
            val entry = sections[key] ?: return
            if (entry.identity != identity || start.second != capture.canonical.sourceRevision || capture.epoch != GeometryStore.epoch()) return
            starts.remove(key)
            requestKeys.remove(key)
            if (accel.triangleCount == 0) {
                entry.state = OnDemandSectionState.EMPTY_MESH
                entry.packet = null
                retires.add(identity)
                proxyKeys.remove(key)
                buildKeys.remove(key)
            } else {
                entry.state = OnDemandSectionState.READY_TO_BUILD
                entry.pendingLights = lights
                entry.packet = SectionBuildPacket(key, capture.epoch, pos.x(), pos.y(), pos.z(), accel, prepared,
                    capture.canonical.sourceRevision, ++nextRevision, sizing = sizing,
                    cost = BlasSizer.computeCost(prepared, accel.attrs.size, sizing, opacity),
                    incarnation = identity.incarnation, opacity = opacity)
                buildKeys.add(key)
            }
            revision++
        }
    }

    internal fun markBlockChanged(pos: BlockPos) = synchronized(lock) {
        val editRevision = GeometryCapture.reserveRevision()
        for (key in blockEditSections(pos.x, pos.y, pos.z)) {
            val entry = sections[key]
            if (entry == null) editRevisions[key] = editRevision else entry.editRevision = editRevision
            invalidateSection(key)
            occupancyChecks.add(key)
            pendingEdits.add(key)
        }
    }

    internal fun markUncompiled(key: Long) = synchronized(lock) {
        val editRevision = GeometryCapture.reserveRevision()
        val entry = sections[key]
        if (entry == null) editRevisions[key] = editRevision else entry.editRevision = editRevision
        invalidateSection(key)
    }

    private fun invalidateSection(key: Long) {
        val old = sections[key] ?: return
        if (old.state == OnDemandSectionState.PROXY) return
        starts.remove(key)
        buildKeys.remove(key)
        if (old.resident && old.state != OnDemandSectionState.EMPTY_MESH) {
            old.state = OnDemandSectionState.REQUESTED
            old.packet = null
            old.pendingLights = null
            requestKeys.add(key)
            revision++
            return
        }
        sections.remove(key)
        retire(old)
        proxyKeys.remove(key)
        requestKeys.remove(key)
        val state = when (old.state) {
            OnDemandSectionState.BUILT, OnDemandSectionState.READY_TO_BUILD, OnDemandSectionState.REQUESTED -> OnDemandSectionState.REQUESTED
            else -> OnDemandSectionState.PROXY
        }
        sections[key] = Entry(SectionIdentity(key, ++nextIncarnation), state).also { it.editRevision = old.editRevision }
        proxyKeys.add(key)
        if (state == OnDemandSectionState.REQUESTED) requestKeys.add(key)
        revision++
    }

    private fun removeSection(key: Long, entry: Entry) {
        starts.remove(key)
        proxyKeys.remove(key)
        buildKeys.remove(key)
        requestKeys.remove(key)
        pendingEdits.remove(key)
        retire(entry)
        revision++
    }

    internal fun markAllAir(key: Long) = synchronized(lock) {
        val entry = sections.remove(key) ?: return@synchronized
        if (entry.editRevision != Long.MIN_VALUE) editRevisions[key] = entry.editRevision
        if (key in pendingEdits) editedRetires.add(entry.identity)
        removeSection(key, entry)
    }

    private fun refreshOccupancy(key: Long, chunk: LevelChunk) {
        val index = chunk.getSectionIndexFromSectionY(SectionPos.y(key))
        if (index !in chunk.sections.indices) return
        if (chunk.sections[index].hasOnlyAir()) {
            markAllAir(key)
        } else {
            registerNonAir(key)
        }
    }

    fun upload() {
        val mc = Minecraft.getInstance()
        val current = mc.level ?: return clearSceneState()
        if (level !== current) { clearSceneState(); synchronized(lock) { level = current } }
        val camera = mc.gameRenderer.mainCamera().position()
        RequestedSectionMesher.camera = camera
        val cx = SectionPos.blockToSectionCoord(camera.x)
        val cz = SectionPos.blockToSectionCoord(camera.z)
        val cameraKey = SectionPos.asLong(cx, 0, cz)
        val radius = LuminaConfig.accelSectionRadius
        val chunkEvents = current.chunkSource as? LoadedChunkRevision
        val chunkRevision = chunkEvents?.`lumina$getLoadedChunksRevision`() ?: 0L
        val changedColumns = chunkEvents?.`lumina$takeChangedColumns`()
        val requests = synchronized(lock) {
            frame++
            if (cameraKey != cameraSection || scannedRadius != radius || chunkRevision != loadedRevision) {
                val evicted = columns.long2ObjectEntrySet().iterator()
                while (evicted.hasNext()) {
                    val column = evicted.next().longKey
                    val x = columnX(column)
                    val z = columnZ(column)
                    if (abs(x - cx) <= radius + 4 && abs(z - cz) <= radius + 4 && current.chunkSource.hasChunk(x, z)) continue
                    evicted.remove()
                    removeColumnSections(current, x, z)
                }
                for (x in cx - radius..cx + radius) for (z in cz - radius..cz + radius) loadColumn(current, x, z)
                cameraSection = cameraKey; scannedRadius = radius; loadedRevision = chunkRevision
            } else if (changedColumns != null) {
                for (column in changedColumns) {
                    val x = columnX(column)
                    val z = columnZ(column)
                    if (current.chunkSource.hasChunk(x, z)) {
                        if (abs(x - cx) <= radius && abs(z - cz) <= radius) loadColumn(current, x, z)
                    } else if (columns.remove(column) != null) {
                        removeColumnSections(current, x, z)
                    }
                }
            }
            for (key in occupancyChecks) {
                val x = SectionPos.x(key)
                val z = SectionPos.z(key)
                if (!sections.containsKey(key) && (abs(x - cx) > radius || abs(z - cz) > radius)) continue
                if (!current.chunkSource.hasChunk(x, z)) continue
                val chunk = current.getChunk(x, z)
                if (chunk !is EmptyLevelChunk) refreshOccupancy(key, chunk)
            }
            occupancyChecks.clear()
            sections[SectionPos.asLong(BlockPos.containing(camera))]?.let { if (it.state == OnDemandSectionState.PROXY) request(it) }
            takeRequests()
        }
        meshRequestedSections(current, requests)
    }

    private fun removeColumnSections(current: ClientLevel, x: Int, z: Int) {
        for (y in current.minSectionY until current.maxSectionY) {
            val key = SectionPos.asLong(x, y, z)
            sections.remove(key)?.let { removeSection(key, it) }
            editRevisions.remove(key)
        }
    }

    private fun loadColumn(current: ClientLevel, x: Int, z: Int) {
        if (!current.chunkSource.hasChunk(x, z)) return
        val chunk = current.getChunk(x, z)
        if (chunk is EmptyLevelChunk) return
        val previous = columns.put(columnKey(x, z), chunk)
        if (previous === chunk) return
        val replacementRevision = if (previous != null) GeometryCapture.reserveRevision() else Long.MIN_VALUE
        for (y in current.minSectionY until current.maxSectionY) {
            val key = SectionPos.asLong(x, y, z)
            if (previous != null) {
                sections.remove(key)?.let { removeSection(key, it) }
                editRevisions[key] = replacementRevision
            }
            refreshOccupancy(key, chunk)
            val index = chunk.getSectionIndexFromSectionY(y)
            if (index in chunk.sections.indices && !chunk.sections[index].hasOnlyAir()) invalidateHorizontalNeighbours(x, y, z)
        }
    }

    private fun invalidateHorizontalNeighbours(x: Int, y: Int, z: Int) {
        for (dx in -1..1) for (dz in -1..1) {
            if (dx != 0 || dz != 0) invalidateSection(SectionPos.asLong(x + dx, y, z + dz))
        }
    }

    internal fun reportMemoryPressure() = synchronized(lock) { memoryPressure = true }

    private fun holdsBlas(entry: Entry): Boolean =
        entry.resident && entry.state != OnDemandSectionState.EMPTY_MESH

    internal val currentFrame: Long get() = synchronized(lock) { frame }

    /** Demotes the least recently ray-queried resident sections; [touchedFrame] supplies built-section hits by key. */
    internal fun relieveMemoryPressure(touchedFrame: (Long) -> Long) = synchronized(lock) {
        if (!memoryPressure || frame - pressureEvictFrame < PRESSURE_EVICT_FRAMES) return@synchronized
        memoryPressure = false
        pressureEvictFrame = frame
        val oldest = java.util.PriorityQueue<Entry>(PRESSURE_EVICTIONS + 1, compareByDescending { it.queriedFrame })
        for (candidate in sections.values) {
            if (!holdsBlas(candidate)) continue
            candidate.queriedFrame = maxOf(candidate.queriedFrame, touchedFrame(candidate.identity.key))
            if (frame - candidate.queriedFrame <= RECENTLY_QUERIED_FRAMES) continue
            oldest.add(candidate)
            if (oldest.size > PRESSURE_EVICTIONS) oldest.poll()
        }
        oldest.map { it.identity.key }.forEach(::demoteSection)
    }

    private fun demoteSection(key: Long) {
        val old = sections.remove(key) ?: return
        starts.remove(key)
        buildKeys.remove(key)
        requestKeys.remove(key)
        retire(old)
        sections[key] = Entry(SectionIdentity(key, ++nextIncarnation), OnDemandSectionState.PROXY)
            .also { it.editRevision = old.editRevision }
        proxyKeys.add(key)
        revision++
    }

    private fun takeRequests(): List<SectionIdentity> {
        if (requestKeys.isEmpty()) return emptyList()
        return requestKeys.mapNotNull { sections[it]?.identity }.also { requestKeys.clear() }
    }

    private fun meshRequestedSections(current: ClientLevel, requests: List<SectionIdentity>) {
        if (requests.isEmpty()) return
        val compiler = RequestedSectionMesher.compiler()
        val regions = RenderRegionCache()
        for (identity in requests) {
            RequestedSectionMesher.submit(current, identity.key, compiler, regions) { requeueIfUncaptured(identity) }
        }
    }

    private fun requeueIfUncaptured(identity: SectionIdentity) = synchronized(lock) {
        val entry = sections[identity.key] ?: return@synchronized
        if (entry.identity == identity && entry.state == OnDemandSectionState.REQUESTED) requestKeys.add(identity.key)
    }

    fun refreshAccelRadius() { synchronized(lock) { scannedRadius = -1 } }
    fun invalidateGeometryEpoch() { clearSceneState() }
    fun onLevelChange(newLevel: ClientLevel?) { synchronized(lock) { clearSceneState(); level = newLevel } }
    fun consumeInvalidate(): Boolean = synchronized(lock) { val result = invalidate; invalidate = false; result }
    private fun clearSceneState(): Unit = synchronized(lock) {
        sections.clear(); editRevisions.clear(); pendingEdits.clear(); landedEdits.clear(); proxyKeys.clear(); buildKeys.clear(); requestKeys.clear(); columns.clear(); retires.clear(); starts.clear(); emissive.clear()
        occupancyChecks.clear()
        editedRetires.clear()
        RequestedSectionMesher.clear()
        emissiveRevision++; revision++; invalidate = true; level = null
        cameraSection = Long.MIN_VALUE; scannedRadius = -1; loadedRevision = Long.MIN_VALUE
        memoryPressure = false
    }
    override fun close() { clearSceneState() }
}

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
    val atlas = AtlasAlphaMask.current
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
            thin = PackedTriangles.thin(meta),
            faceFlags = PackedTriangles.faceFlags(meta),
            texelsPerBlock = TriangleRecord.texelsPerBlock(d, base, atlas.width, atlas.height),
            rainReach = packed.rainReach(i),
        )
        TriangleRecord.writeTangent(attrs, out * TriangleRecord.UINTS, d, base)
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

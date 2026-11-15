package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.GeometryCapture
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.accel.streaming.blockEditSections
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.level.chunk.LevelChunk
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class SectionAccelArrays(
    val vertices: FloatArray, val attrs: IntArray, val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int, val mediumCells: IntArray? = null,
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

interface LoadedChunkRevision {
    fun `lumina$getLoadedChunksRevision`(): Long
}

private const val MAX_REQUEST_MESHES_PER_FRAME = 64
private const val MAX_MESHER_BACKLOG = 128
private const val REQUEST_COPY_BUDGET_NANOS = 2_000_000L
private const val MAX_REQUEST_SCAN_PER_FRAME = 512
private const val REQUEST_RETRY_FRAMES = 120
private const val PRESSURE_EVICT_FRAMES = 30
private const val PRESSURE_EVICTIONS = 256
private const val RECENTLY_QUERIED_FRAMES = 240

internal enum class OnDemandSectionState { PROXY, REQUESTED, READY_TO_BUILD, BUILT, EMPTY_MESH }

class HardwareRayScene : AutoCloseable {
    private class Entry(val identity: SectionIdentity, var state: OnDemandSectionState) {
        var sourceRevision = Long.MIN_VALUE
        var editRevision = Long.MIN_VALUE
        var packet: SectionBuildPacket? = null
        var recaptureFrame = 0L
        var queriedFrame = 0L
        var resident = false
        var pendingLights: IntArray? = null
    }

    private val lock = Any()
    private val sections = HashMap<Long, Entry>()
    private val editRevisions = HashMap<Long, Long>()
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

    internal fun isCaptureLevel(lightEngine: net.minecraft.world.level.lighting.LevelLightEngine): Boolean =
        synchronized(lock) { level?.lightEngine === lightEngine }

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
        if (key !in sections) {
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
            val entry = sections[id.key]
            if (entry?.identity == id && entry.state == OnDemandSectionState.EMPTY_MESH) removeEmissive(id.key)
        }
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
                revision++
            }
        }
    }
    internal fun markRayRequested(ids: List<SectionIdentity>) = synchronized(lock) {
        ids.forEach { id ->
            val entry = sections[id.key]
            if (entry?.identity == id && entry.state == OnDemandSectionState.PROXY) {
                entry.state = OnDemandSectionState.REQUESTED
                entry.recaptureFrame = 0
                requestKeys.add(id.key)
            } else if (entry?.identity == id) {
                entry.queriedFrame = frame
            }
        }
    }

    fun wantsSection(sectionPos: SectionPos): Boolean = synchronized(lock) {
        when (sections[sectionPos.asLong()]?.state) {
            OnDemandSectionState.REQUESTED, OnDemandSectionState.READY_TO_BUILD, OnDemandSectionState.BUILT -> true
            else -> false
        }
    }

    internal fun markCaptureStarted(key: Long, sourceRevision: Long, lightEngine: net.minecraft.world.level.lighting.LevelLightEngine? = null) = synchronized(lock) {
        if (lightEngine != null && level?.lightEngine !== lightEngine) return@synchronized
        val entry = sections[key] ?: return@synchronized
        if (entry.state == OnDemandSectionState.PROXY || entry.state == OnDemandSectionState.EMPTY_MESH) return@synchronized
        if (sourceRevision <= entry.editRevision) return@synchronized
        if (sourceRevision > entry.sourceRevision) {
            entry.sourceRevision = sourceRevision
            starts[key] = entry.identity to sourceRevision
        }
    }

    internal fun capture(pos: SectionPos, capture: SectionCapture) {
        val key = pos.asLong()
        val identity = synchronized(lock) {
            val start = starts[key] ?: return
            if (start.second != capture.canonical.sourceRevision || capture.epoch != GeometryStore.epoch()) return
            start.first
        }
        val accel = packHwSectionAccel(capture.fallback).let {
            if (capture.mediumCells == null || it.triangleCount == 0) it else it.copy(mediumCells = capture.mediumCells)
        }
        val lights = me.snowmii.lumina.engine.gi.sectionNeeAtTriangles(accel)
        val prepared = prepareBlas(accel)
        val opacity = if (accel.triangleCount == 0 || !BlasSizer.micromapsEnabled) OpacityMicromapData.EMPTY
            else OpacityMicromapData.bake(prepared, accel, me.snowmii.lumina.engine.material.AtlasAlphaMask.current)
        val sizing = if (accel.triangleCount == 0) BlasSizing.EMPTY
            else BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount, opacity)
        synchronized(lock) {
            val entry = sections[key] ?: return
            if (entry.identity != identity || starts[key] != (identity to capture.canonical.sourceRevision) || capture.epoch != GeometryStore.epoch()) return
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
                    cost = BlasSizer.computeCost(prepared, accel.attrs.size + (accel.mediumCells?.size ?: 0), sizing, opacity),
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
            old.recaptureFrame = 0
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
        retire(entry)
        revision++
    }

    private fun refreshOccupancy(key: Long, chunk: LevelChunk) {
        val index = chunk.getSectionIndexFromSectionY(SectionPos.y(key))
        if (index !in chunk.sections.indices) return
        if (chunk.sections[index].hasOnlyAir()) {
            sections.remove(key)?.let { entry ->
                if (entry.editRevision != Long.MIN_VALUE) editRevisions[key] = entry.editRevision
                removeSection(key, entry)
            }
        } else {
            registerNonAir(key)
        }
    }

    fun upload() {
        val mc = Minecraft.getInstance()
        val current = mc.level ?: return clearSceneState()
        if (level !== current) { clearSceneState(); synchronized(lock) { level = current } }
        val camera = mc.gameRenderer.mainCamera().position()
        val cx = SectionPos.blockToSectionCoord(camera.x)
        val cz = SectionPos.blockToSectionCoord(camera.z)
        val cameraKey = SectionPos.asLong(cx, 0, cz)
        val radius = LuminaConfig.accelSectionRadius
        val chunkRevision = (current.chunkSource as? LoadedChunkRevision)?.`lumina$getLoadedChunksRevision`() ?: 0L
        synchronized(lock) {
            frame++
            if (cameraKey != cameraSection || scannedRadius != radius || chunkRevision != loadedRevision) {
                val evicted = columns.long2ObjectEntrySet().iterator()
                while (evicted.hasNext()) {
                    val column = evicted.next().longKey
                    val x = (column shr 32).toInt()
                    val z = column.toInt()
                    if (abs(x - cx) <= radius + 4 && abs(z - cz) <= radius + 4 && current.chunkSource.hasChunk(x, z)) continue
                    evicted.remove()
                    for (y in current.minSectionY until current.maxSectionY) {
                        val key = SectionPos.asLong(x, y, z)
                        sections.remove(key)?.let { removeSection(key, it) }
                        editRevisions.remove(key)
                    }
                }
                for (x in cx - radius..cx + radius) for (z in cz - radius..cz + radius) {
                    if (!current.chunkSource.hasChunk(x, z)) continue
                    val chunk = current.getChunk(x, z)
                    if (chunk is EmptyLevelChunk) continue
                    val previous = columns.put((x.toLong() shl 32) or (z.toLong() and 0xFFFFFFFFL), chunk)
                    if (previous === chunk) continue
                    val replacementRevision = if (previous != null) GeometryCapture.reserveRevision() else Long.MIN_VALUE
                    for (y in current.minSectionY until current.maxSectionY) {
                        val key = SectionPos.asLong(x, y, z)
                        if (previous != null) {
                            sections.remove(key)?.let { removeSection(key, it) }
                            editRevisions[key] = replacementRevision
                        }
                        refreshOccupancy(key, chunk)
                    }
                }
                cameraSection = cameraKey; scannedRadius = radius; loadedRevision = chunkRevision
            }
            for (key in occupancyChecks) {
                val x = SectionPos.x(key)
                val z = SectionPos.z(key)
                if (key !in sections && (abs(x - cx) > radius || abs(z - cz) > radius)) continue
                if (!current.chunkSource.hasChunk(x, z)) continue
                val chunk = current.getChunk(x, z)
                if (chunk !is EmptyLevelChunk) refreshOccupancy(key, chunk)
            }
            occupancyChecks.clear()
            relieveMemoryPressure()
            meshRequestedSections(current)
        }
    }

    internal fun reportMemoryPressure() = synchronized(lock) { memoryPressure = true }

    private fun holdsBlas(entry: Entry): Boolean =
        entry.resident && entry.state != OnDemandSectionState.EMPTY_MESH

    private fun relieveMemoryPressure() {
        if (!memoryPressure || frame - pressureEvictFrame < PRESSURE_EVICT_FRAMES) return
        memoryPressure = false
        pressureEvictFrame = frame
        val oldest = java.util.PriorityQueue<Map.Entry<Long, Entry>>(PRESSURE_EVICTIONS + 1,
            compareByDescending { it.value.queriedFrame })
        for (candidate in sections.entries) {
            if (!holdsBlas(candidate.value) || frame - candidate.value.queriedFrame <= RECENTLY_QUERIED_FRAMES) continue
            oldest.add(candidate)
            if (oldest.size > PRESSURE_EVICTIONS) oldest.poll()
        }
        oldest.map { it.key }.forEach(::demoteSection)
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

    private fun meshRequestedSections(current: ClientLevel) {
        val budget = minOf(MAX_REQUEST_MESHES_PER_FRAME, MAX_MESHER_BACKLOG - RequestedSectionMesher.backlog)
        if (budget <= 0 || requestKeys.isEmpty()) return
        val compiler = RequestedSectionMesher.compiler()
        val regions = RenderRegionCache()
        var submitted = 0
        var scanned = 0
        val retry = ArrayList<Long>()
        val deadline = System.nanoTime() + REQUEST_COPY_BUDGET_NANOS
        val iterator = requestKeys.iterator()
        while (iterator.hasNext() && submitted < budget && scanned++ < MAX_REQUEST_SCAN_PER_FRAME && System.nanoTime() < deadline) {
            val key = iterator.next()
            val entry = sections[key] ?: continue
            if (frame < entry.recaptureFrame) continue
            RequestedSectionMesher.submit(current, key, compiler, regions)
            entry.recaptureFrame = frame + REQUEST_RETRY_FRAMES
            iterator.remove()
            retry += key
            submitted++
        }
        requestKeys.addAll(retry)
    }

    fun refreshAccelRadius() { synchronized(lock) { scannedRadius = -1 } }
    fun invalidateGeometryEpoch() { clearSceneState() }
    fun onLevelChange(newLevel: ClientLevel?) { synchronized(lock) { clearSceneState(); level = newLevel } }
    fun consumeInvalidate(): Boolean = synchronized(lock) { val result = invalidate; invalidate = false; result }
    private fun clearSceneState(): Unit = synchronized(lock) {
        sections.clear(); editRevisions.clear(); proxyKeys.clear(); buildKeys.clear(); requestKeys.clear(); columns.clear(); retires.clear(); starts.clear(); emissive.clear()
        occupancyChecks.clear()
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

private const val FULL_BLOCK_AREA = 6f
internal const val MAX_EMITTER_BOOST = 16f

internal fun compensateSmallEmitters(vertices: FloatArray, attrs: IntArray, triangleCount: Int) {
    var bounds: FloatArray? = null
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
            thin = PackedTriangles.thin(meta),
        )
        TriangleRecord.writeTangent(attrs, out * TriangleRecord.UINTS, d, base)
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

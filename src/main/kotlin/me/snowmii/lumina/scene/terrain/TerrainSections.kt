package me.snowmii.lumina.scene.terrain

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongIterator
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.StaticBlas
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import java.util.concurrent.ConcurrentLinkedQueue

internal enum class SectionState { PROXY, REQUESTED, BUILT, EMPTY }

internal class MeshResult(val key: Long, val request: Long, val packet: SectionBuildPacket?)

internal fun sectionRequestCapacity(freePacks: Int, poolCapacity: Int, meshing: Int, ready: Int): Int =
    minOf(freePacks, poolCapacity - meshing - ready).coerceAtLeast(0)

internal fun sectionsTouchedBy(pos: BlockPos): List<Long> {
    val sx = SectionPos.blockToSectionCoord(pos.x)
    val sy = SectionPos.blockToSectionCoord(pos.y)
    val sz = SectionPos.blockToSectionCoord(pos.z)
    fun step(rel: Int) = if (rel == 0) -1 else if (rel == SectionPos.SECTION_SIZE - 1) 1 else 0
    return buildList(4) {
        add(SectionPos.asLong(sx, sy, sz))
        step(SectionPos.sectionRelative(pos.x)).takeIf { it != 0 }?.let { add(SectionPos.asLong(sx + it, sy, sz)) }
        step(SectionPos.sectionRelative(pos.y)).takeIf { it != 0 }?.let { add(SectionPos.asLong(sx, sy + it, sz)) }
        step(SectionPos.sectionRelative(pos.z)).takeIf { it != 0 }?.let { add(SectionPos.asLong(sx, sy, sz + it)) }
    }
}

internal inline fun selectNearestRequests(
    pending: LongIterator, cx: Int, cy: Int, cz: Int, limit: Int, eligible: (Long) -> Boolean,
): LongArray {
    if (limit <= 0) return LongArray(0)
    val nearest = LongArray(limit)
    val distances = LongArray(limit)
    var count = 0
    while (pending.hasNext()) {
        val key = pending.nextLong()
        val dx = (SectionPos.x(key) - cx).toLong()
        val dy = (SectionPos.y(key) - cy).toLong()
        val dz = (SectionPos.z(key) - cz).toLong()
        val distance = dx * dx + dy * dy + dz * dz
        if (count == limit && distance >= distances[limit - 1] || !eligible(key)) continue
        var slot = if (count < limit) count++ else limit - 1
        while (slot > 0 && distances[slot - 1] > distance) {
            nearest[slot] = nearest[slot - 1]; distances[slot] = distances[slot - 1]; slot--
        }
        nearest[slot] = key; distances[slot] = distance
    }
    return nearest.copyOf(count)
}

class TerrainSections(private val lightSink: LightSink) {
    internal class Section(val key: Long) {
        var state = SectionState.PROXY
        var request = 0L
        var blas: StaticBlas? = null
        var lightBase = 0
        var dirty = false
    }

    internal val sections = Long2ObjectOpenHashMap<Section>()
    internal val pendingRequests = LongOpenHashSet()
    internal val builtKeys = LongOpenHashSet()
    private val rebuilt = ConcurrentLinkedQueue<Long>()
    private var nextRequest = 1L
    var revision: Long = 0L
        private set

    fun drainRebuiltSections(): LongArray {
        val out = ArrayList<Long>()
        while (true) {
            out += rebuilt.poll() ?: break
        }
        return if (out.isEmpty()) LongArray(0) else out.toLongArray()
    }

    fun request(key: Long) {
        val sec = sections.get(key)
        if (sec != null && (sec.state == SectionState.BUILT || sec.state == SectionState.EMPTY) && !sec.dirty) return
        pendingRequests.add(key)
    }

    fun markDirty(pos: BlockPos) {
        for (key in sectionsTouchedBy(pos)) {
            val sec = sections.get(key) ?: continue
            sec.dirty = true
            pendingRequests.add(key)
            rebuilt.add(key)
            revision++
        }
    }

    fun markSectionDirty(sx: Int, sy: Int, sz: Int) {
        val key = SectionPos.asLong(sx, sy, sz)
        sections.get(key)?.let { it.dirty = true }
        pendingRequests.add(key)
        rebuilt.add(key)
        revision++
    }

    internal fun onChunkUnload(chunk: ChunkPos): List<StaticBlas> {
        val removed = ArrayList<StaticBlas>()
        pendingRequests.removeIf { SectionPos.x(it) == chunk.x() && SectionPos.z(it) == chunk.z() }
        val it = sections.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next()
            if (SectionPos.x(e.longKey) != chunk.x() || SectionPos.z(e.longKey) != chunk.z()) continue
            e.value.blas?.let { removed += it }
            lightSink.removeTerrainSection(e.longKey)
            builtKeys.remove(e.longKey)
            rebuilt.add(e.longKey)
            it.remove()
            revision++
        }
        return removed
    }

    internal fun takeRequestToken(key: Long): Long {
        val sec = sections.computeIfAbsent(key) { Section(it) }
        sec.state = SectionState.REQUESTED
        val req = nextRequest++
        sec.request = req
        sec.dirty = false
        pendingRequests.remove(key)
        return req
    }

    internal fun installBuilt(key: Long, request: Long, blas: StaticBlas?, lightBase: Int): StaticBlas? {
        val sec = sections.get(key) ?: run { blas?.close(); return null }
        if (sec.request != request) {
            blas?.close(); return null
        }
        val old = sec.blas
        sec.blas = blas
        sec.lightBase = lightBase
        sec.state = if (blas != null) SectionState.BUILT else SectionState.EMPTY
        if (blas != null) builtKeys.add(key) else builtKeys.remove(key)
        rebuilt.add(key)
        revision++
        return old
    }

    internal fun proxyKeys(cameraSection: Long, radius: Int): LongArray {
        val cx = SectionPos.x(cameraSection)
        val cy = SectionPos.y(cameraSection)
        val cz = SectionPos.z(cameraSection)
        val out = ArrayList<Long>()
        val it = sections.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.state != SectionState.PROXY && e.value.state != SectionState.REQUESTED) continue
            val dx = kotlin.math.abs(SectionPos.x(e.longKey) - cx)
            val dz = kotlin.math.abs(SectionPos.z(e.longKey) - cz)
            if (dx <= radius && dz <= radius) out += e.longKey
        }
        return out.toLongArray()
    }

    internal fun clear(): List<StaticBlas> {
        val old = ArrayList<StaticBlas>()
        for (s in sections.values) s.blas?.let { old += it }
        sections.clear()
        pendingRequests.clear()
        builtKeys.clear()
        rebuilt.clear()
        lightSink.clearTerrain()
        revision++
        return old
    }
}

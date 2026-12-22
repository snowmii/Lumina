package me.snowmii.lumina.scene.terrain

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongIterator
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.StaticBlas
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity

internal class MeshResult(val key: Long, val request: Long, val packet: SectionBuildPacket?, val blockEntities: List<BlockEntity>)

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

internal inline fun nearestSections(
    candidates: LongIterator, cx: Int, cy: Int, cz: Int, limit: Int, eligible: (Long) -> Boolean,
): LongArray {
    if (limit <= 0) return LongArray(0)
    val nearest = LongArray(limit)
    val distances = LongArray(limit)
    var count = 0
    while (candidates.hasNext()) {
        val key = candidates.nextLong()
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

/** Every section of a loaded column. Its first mesh replaces a proxy box; later meshes replace geometry. */
class TerrainSections(private val lightSink: LightSink) {
    internal class Section {
        var request = 0L
        var blas: StaticBlas? = null
        var lightBase = 0
    }

    internal val sections = Long2ObjectOpenHashMap<Section>()
    internal val builtKeys = LongOpenHashSet()
    private val unmeshed = LongOpenHashSet()
    private val seen = LongOpenHashSet()
    private val waiting = LongOpenHashSet()
    private var nextRequest = 1L
    var revision: Long = 0L
        private set

    internal fun load(key: Long, onlyAir: Boolean) {
        if (sections.containsKey(key)) return
        sections.put(key, Section())
        if (onlyAir) return
        unmeshed.add(key); waiting.add(key)
        revision++
    }

    internal fun remesh(key: Long) {
        if (!sections.containsKey(key)) return
        waiting.remove(key); seen.add(key)
    }

    /** Every mesh made so far, or being made right now, is out of date. Old geometry stays until its new mesh lands. */
    internal fun remeshAll() {
        seen.addAll(builtKeys)
        unmeshed.forEach { if (it !in waiting) seen.add(it) }
    }

    fun markDirty(pos: BlockPos) = sectionsTouchedBy(pos).forEach(::remesh)

    internal fun rayHit(key: Long) {
        if (waiting.remove(key)) seen.add(key)
    }

    internal fun isMeshed(key: Long): Boolean = sections.containsKey(key) && key !in unmeshed

    /** Seen and edited sections first, then the rest; nearest first within each. */
    internal fun nextToMesh(cx: Int, cy: Int, cz: Int, limit: Int, eligible: (Long) -> Boolean): LongArray {
        val first = nearestSections(seen.iterator(), cx, cy, cz, limit, eligible)
        return first + nearestSections(waiting.iterator(), cx, cy, cz, limit - first.size, eligible)
    }

    internal fun unloadColumn(chunk: ChunkPos, sectionYs: IntRange): List<StaticBlas> {
        val removed = ArrayList<StaticBlas>()
        for (sy in sectionYs) {
            val key = SectionPos.asLong(chunk.x(), sy, chunk.z())
            val section = sections.remove(key) ?: continue
            unmeshed.remove(key); seen.remove(key); waiting.remove(key); builtKeys.remove(key)
            section.blas?.let { removed += it }
            lightSink.removeTerrainSection(key)
            revision++
        }
        return removed
    }

    internal fun takeRequestToken(key: Long): Long {
        val request = nextRequest++
        checkNotNull(sections.get(key)).request = request
        seen.remove(key); waiting.remove(key)
        return request
    }

    internal fun isCurrent(result: MeshResult): Boolean = sections.get(result.key)?.request == result.request

    internal fun install(key: Long, blas: StaticBlas?, lightBase: Int): StaticBlas? {
        val sec = checkNotNull(sections.get(key))
        val old = sec.blas
        sec.blas = blas
        sec.lightBase = lightBase
        if (blas != null) builtKeys.add(key) else builtKeys.remove(key)
        unmeshed.remove(key)
        revision++
        return old
    }

    /** Built geometry sits at new addresses. */
    internal fun relocated() {
        revision++
    }

    internal fun proxyKeys(): LongArray = unmeshed.toLongArray()

    internal fun clear(): List<StaticBlas> {
        val old = ArrayList<StaticBlas>()
        for (s in sections.values) s.blas?.let { old += it }
        sections.clear()
        unmeshed.clear(); seen.clear(); waiting.clear(); builtKeys.clear()
        lightSink.clearTerrain()
        revision++
        return old
    }
}

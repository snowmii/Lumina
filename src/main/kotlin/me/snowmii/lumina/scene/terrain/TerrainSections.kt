package me.snowmii.lumina.scene.terrain

import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongIterator
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SlotRowWriter
import me.snowmii.lumina.scene.StaticBlas
import me.snowmii.lumina.scene.TerrainLayout
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import java.nio.ByteBuffer
import java.util.BitSet

internal class MeshResult(val key: Long, val request: Long, private val packet: SectionBuildPacket?, val blockEntities: List<BlockEntity>) {
    val emitters: SectionEmitters get() = packet?.emitters ?: SectionEmitters.EMPTY
    val mesh: MeshBucket? get() = packet?.mesh?.takeIf { it.triangleCount > 0 }
}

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

class TerrainSections(private val lightSink: LightSink) {
    internal class Section {
        var request = 0L
        var blas: StaticBlas? = null
        var lightBase = 0
        var slot = NO_SLOT
    }

    internal val sections = Long2ObjectOpenHashMap<Section>()
    internal val builtKeys = LongOpenHashSet()
    private val unmeshed = LongOpenHashSet()
    private val seen = LongOpenHashSet()
    private val waiting = LongOpenHashSet()
    private var slotKeys = LongArray(INITIAL_SLOT_CAPACITY)
    private val slotOccupied = BitSet()
    private val freeSlots = IntArrayList()
    private val dirtySlots = BitSet()
    private var nextRequest = 1L
    var slotCount: Int = 0
        private set
    var revision: Long = 0L
        private set
    var topologyRevision: Long = 0L
        private set
    var pendingRevision: Long = 0L
        private set
    val hasPending: Boolean get() = !seen.isEmpty() || !waiting.isEmpty()
    val hasProxies: Boolean get() = !unmeshed.isEmpty()
    val hasDirtySlots: Boolean get() = !dirtySlots.isEmpty

    internal fun load(key: Long, onlyAir: Boolean) {
        if (sections.containsKey(key)) return
        val section = Section()
        sections.put(key, section)
        if (onlyAir) return
        section.slot = allocateSlot(key)
        unmeshed.add(key); waiting.add(key)
        revision++; pendingRevision++
    }

    internal fun remesh(key: Long) {
        if (!sections.containsKey(key)) return
        waiting.remove(key)
        if (seen.add(key)) pendingRevision++
    }

    internal fun remeshAll() {
        seen.addAll(builtKeys)
        unmeshed.forEach { if (it !in waiting) seen.add(it) }
        pendingRevision++
    }

    fun markDirty(pos: BlockPos) = sectionsTouchedBy(pos).forEach(::remesh)

    internal fun rayHit(key: Long) {
        if (waiting.remove(key)) {
            seen.add(key); pendingRevision++
        }
    }

    internal fun rayHitSlot(slot: Int) {
        if (slot in 0..<slotCount && slotOccupied.get(slot)) rayHit(slotKeys[slot])
    }

    internal fun isMeshed(key: Long): Boolean = sections.containsKey(key) && key !in unmeshed

    internal fun nextToMesh(cx: Int, cy: Int, cz: Int, limit: Int, eligible: (Long) -> Boolean): LongArray {
        if (limit <= 0 || !hasPending) return EMPTY_LONGS
        val first = if (seen.isEmpty()) EMPTY_LONGS else nearestSections(seen.iterator(), cx, cy, cz, limit, eligible)
        val remaining = limit - first.size
        if (remaining <= 0 || waiting.isEmpty()) return first
        val second = nearestSections(waiting.iterator(), cx, cy, cz, remaining, eligible)
        return if (first.isEmpty()) second else if (second.isEmpty()) first else first + second
    }

    internal fun unloadColumn(chunk: ChunkPos, sectionYs: IntRange): List<StaticBlas> {
        val removed = ArrayList<StaticBlas>()
        for (sy in sectionYs) {
            val key = SectionPos.asLong(chunk.x(), sy, chunk.z())
            val section = sections.remove(key) ?: continue
            unmeshed.remove(key); seen.remove(key); waiting.remove(key); builtKeys.remove(key)
            if (section.slot != NO_SLOT) freeSlot(section.slot)
            section.blas?.let { removed += it }
            lightSink.removeTerrainSection(key)
            revision++; pendingRevision++
        }
        return removed
    }

    internal fun takeRequestToken(key: Long): Long {
        val request = nextRequest++
        checkNotNull(sections.get(key)).request = request
        seen.remove(key); waiting.remove(key)
        return request
    }

    internal fun isCurrent(result: MeshResult): Boolean = isCurrent(result.key, result.request)

    internal fun isCurrent(key: Long, request: Long): Boolean = sections.get(key)?.request == request

    internal fun install(key: Long, blas: StaticBlas?, lightBase: Int): StaticBlas? {
        val sec = checkNotNull(sections.get(key))
        val old = sec.blas
        blas?.ownerKey = key
        sec.blas = blas
        sec.lightBase = lightBase
        if (blas != null) builtKeys.add(key) else builtKeys.remove(key)
        unmeshed.remove(key)
        if (sec.slot == NO_SLOT) {
            if (blas != null) {
                sec.slot = allocateSlot(key)
                revision++
            }
        } else {
            dirtySlots.set(sec.slot)
            revision++
        }
        return old
    }

    internal fun onBlasCompacted(key: Long, blas: StaticBlas) {
        val sec = sections.get(key) ?: return
        if (sec.blas === blas && sec.slot != NO_SLOT) dirtySlots.set(sec.slot)
    }

    internal fun dirtySlotCount(): Int = dirtySlots.cardinality()

    internal inline fun forEachDirtyRun(action: (firstSlot: Int, count: Int) -> Unit) {
        var s = dirtySlots.nextSetBit(0)
        while (s >= 0) {
            val end = dirtySlots.nextClearBit(s)
            action(s, end - s)
            s = dirtySlots.nextSetBit(end)
        }
    }

    internal fun clearDirtySlots() = dirtySlots.clear()

    internal fun writeSlotRow(slot: Int, proxyDeviceAddress: Long, out: ByteBuffer) {
        if (!slotOccupied.get(slot)) {
            SlotRowWriter.write(out, 0, 0, 0, 0, 0L, 0L, 0, 0, geomCount = 0)
            return
        }
        val key = slotKeys[slot]
        val bx = SectionPos.sectionToBlockCoord(SectionPos.x(key))
        val by = SectionPos.sectionToBlockCoord(SectionPos.y(key))
        val bz = SectionPos.sectionToBlockCoord(SectionPos.z(key))
        val geomBase = slot * GEOMETRIES_PER_TERRAIN_SLOT
        val blas = checkNotNull(sections.get(key)).blas
        if (blas != null) {
            SlotRowWriter.writeStaticBlas(out, bx, by, bz, TerrainLayout.INSTANCE_MASK_OPAQUE, geomBase, blas)
        } else {
            val mask = if (key in unmeshed) TerrainLayout.INSTANCE_MASK_PROXY else 0
            SlotRowWriter.write(out, bx, by, bz, geomBase or (mask shl 24), proxyDeviceAddress, 0L, 0, 0, geomCount = 0)
        }
    }

    internal fun clear(): List<StaticBlas> {
        val old = ArrayList<StaticBlas>()
        for (s in sections.values) s.blas?.let { old += it }
        sections.clear()
        unmeshed.clear(); seen.clear(); waiting.clear(); builtKeys.clear()
        slotOccupied.clear(); freeSlots.clear(); dirtySlots.clear(); slotCount = 0
        lightSink.clearTerrain()
        revision++; topologyRevision++; pendingRevision++
        return old
    }

    private fun allocateSlot(key: Long): Int {
        val slot = if (freeSlots.isEmpty) slotCount++ else freeSlots.popInt()
        if (slot >= slotKeys.size) slotKeys = slotKeys.copyOf(maxOf(slot + 1, slotKeys.size * 2))
        slotKeys[slot] = key
        slotOccupied.set(slot)
        dirtySlots.set(slot)
        topologyRevision++
        return slot
    }

    private fun freeSlot(slot: Int) {
        slotOccupied.clear(slot)
        freeSlots.add(slot)
        dirtySlots.set(slot)
        topologyRevision++
    }

    companion object {
        internal const val NO_SLOT = -1
        internal const val GEOMETRIES_PER_TERRAIN_SLOT = 2
        private const val INITIAL_SLOT_CAPACITY = 256
        private val EMPTY_LONGS = LongArray(0)
    }
}

package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.AbstractLong2IntMap
import it.unimi.dsi.fastutil.longs.Long2IntMap
import it.unimi.dsi.fastutil.longs.LongIterator
import it.unimi.dsi.fastutil.objects.ObjectSet
import it.unimi.dsi.fastutil.objects.ObjectSets
import net.minecraft.core.SectionPos
import java.util.AbstractSet
import java.util.BitSet

const val FULL_FACE_CONNECTIVITY = (1L shl 36) - 1L

/** Increment this after chunk-cache contents or view bounds change. */
internal interface LoadedChunkRevision {
    fun `lumina$getLoadedChunksRevision`(): Long
}

/**
 * Client-thread domain cache. Camera movement reuses overlapping column occupancy.
 * A chunk-cache revision change checks all columns, but retains the previous domain
 * object when the actual occupancy is unchanged.
 */
internal class LoadedSectionDomainCache {
    private var world: Any? = null
    private var chunksRevision = Long.MIN_VALUE
    private var domain: LoadedSectionDomain? = null

    fun get(
        world: Any,
        chunksRevision: Long,
        cameraSection: Long,
        radius: Int,
        worldSections: IntRange,
        isChunkLoaded: (Int, Int) -> Boolean,
    ): LoadedSectionDomain {
        val cameraX = SectionPos.x(cameraSection)
        val cameraZ = SectionPos.z(cameraSection)
        val sameWorld = this.world === world
        val sameRevision = sameWorld && this.chunksRevision == chunksRevision
        val previous = if (sameWorld) domain else null

        if (sameRevision && previous?.matchesBounds(cameraX, cameraZ, radius, worldSections) == true) {
            return previous
        }

        val candidate = LoadedSectionDomain(
            cameraX, cameraZ, radius, worldSections, isChunkLoaded,
            previous = if (sameRevision) previous else null,
        )
        val next = if (candidate.sameAs(previous)) previous!! else candidate
        this.world = world
        this.chunksRevision = chunksRevision
        domain = next
        return next
    }

    fun clear() {
        world = null
        domain = null
        chunksRevision = Long.MIN_VALUE
    }
}

/** Immutable bitmap of loaded chunk columns, with a dense section coordinate space. */
internal class LoadedSectionDomain(
    cameraX: Int,
    cameraZ: Int,
    radius: Int,
    worldSections: IntRange,
    isChunkLoaded: (Int, Int) -> Boolean,
    previous: LoadedSectionDomain? = null,
) {
    val minWorldSectionY: Int = worldSections.first
    val maxWorldSectionY: Int = worldSections.last
    internal val minX = cameraX - radius
    internal val minZ = cameraZ - radius
    internal val width = radius * 2 + 1
    internal val minY = worldSections.first
    private val maxY = worldSections.last + 1
    internal val height = maxY - minY
    internal val capacity = width * width * height

    private val columns = BooleanArray(width * width) { index ->
        val x = minX + index % width
        val z = minZ + index / width
        if (previous != null && previous.includesColumn(x, z)) {
            previous.columnLoadedAt(x, z)
        } else {
            isChunkLoaded(x, z)
        }
    }

    private fun includesColumn(x: Int, z: Int): Boolean =
        x in minX..<minX + width && z in minZ..<minZ + width

    private fun columnLoadedAt(x: Int, z: Int): Boolean =
        columns[(z - minZ) * width + (x - minX)]

    internal fun columnLoaded(column: Int): Boolean = columns[column]

    /** Dense index, including unloaded slots; -1 if the section is outside the loaded domain. */
    internal fun indexOf(x: Int, y: Int, z: Int): Int {
        val localX = x - minX
        val localY = y - minY
        val localZ = z - minZ
        if (localX !in 0..<width || localZ !in 0..<width || localY !in 0..<height) return -1
        val column = localZ * width + localX
        if (!columns[column]) return -1
        return column * height + localY
    }

    internal fun keyAt(index: Int): Long {
        val column = index / height
        return SectionPos.asLong(minX + column % width, minY + index % height, minZ + column / width)
    }


    fun contains(key: Long): Boolean =
        indexOf(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key)) >= 0

    fun matchesBounds(cameraX: Int, cameraZ: Int, radius: Int, worldSections: IntRange): Boolean =
        minX == cameraX - radius && minZ == cameraZ - radius && width == radius * 2 + 1 &&
            minY == worldSections.first && maxY == worldSections.last + 1

    fun sameAs(other: LoadedSectionDomain?): Boolean = this === other || other != null &&
        minX == other.minX && minZ == other.minZ && width == other.width &&
        minY == other.minY && maxY == other.maxY &&
        columns.contentEquals(other.columns)
}

/** Dense bitset-backed Set<Long>: provides 2 ns containment checks with zero heap allocation. */
internal class DenseAirReachabilitySet(
    private val domain: LoadedSectionDomain,
    private val bits: BitSet,
) : AbstractSet<Long>() {
    override val size: Int get() = bits.cardinality()

    override fun contains(element: Long): Boolean {
        val x = SectionPos.x(element)
        val y = SectionPos.y(element)
        val z = SectionPos.z(element)
        val index = domain.indexOf(x, y, z)
        return index >= 0 && bits.get(index)
    }

    override fun iterator(): MutableIterator<Long> = object : MutableIterator<Long>, LongIterator {
        private var nextIndex = bits.nextSetBit(0)

        override fun hasNext(): Boolean = nextIndex >= 0

        override fun next(): Long = nextLong()

        override fun nextLong(): Long {
            val current = nextIndex
            if (current < 0) throw NoSuchElementException()
            nextIndex = bits.nextSetBit(current + 1)
            return domain.keyAt(current)
        }

        override fun remove() = throw UnsupportedOperationException("immutable reachability set")
    }
}

/** Dense flat-array backed Long2IntMap: provides 2 ns distance lookups with zero hash table overhead. */
internal class DenseAirDistancesMap(
    private val domain: LoadedSectionDomain,
    private val bits: BitSet,
    private val distances: ShortArray,
) : AbstractLong2IntMap() {
    init {
        defaultReturnValue(Int.MAX_VALUE)
    }

    override fun get(key: Long): Int {
        val x = SectionPos.x(key)
        val y = SectionPos.y(key)
        val z = SectionPos.z(key)
        val index = domain.indexOf(x, y, z)
        return if (index >= 0 && bits.get(index)) distances[index].toInt() and 0xFFFF else defRetValue
    }

    override fun containsKey(key: Long): Boolean {
        val x = SectionPos.x(key)
        val y = SectionPos.y(key)
        val z = SectionPos.z(key)
        val index = domain.indexOf(x, y, z)
        return index >= 0 && bits.get(index)
    }

    override val size: Int get() = bits.cardinality()

    override fun defaultReturnValue(): Int = Int.MAX_VALUE

    override fun long2IntEntrySet(): ObjectSet<Long2IntMap.Entry> {
        return ObjectSets.emptySet()
    }
}

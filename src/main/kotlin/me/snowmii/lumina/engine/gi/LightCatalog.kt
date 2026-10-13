package me.snowmii.lumina.engine.gi

import net.minecraft.core.BlockPos

/**
 * Emissive block cells for learned light sampling, as GPU words (layout in `learned_lights_data.glsl`):
 * 4 words per light, an inclusive prefix of light levels (global power pick), and a block -> light hash.
 *
 * Light indices stay stable while a block stays emissive, so learned lists keep pointing at the same lights
 * across rebuilds; a removed light keeps its slot with level 0 (never picked) until a new light reuses it.
 * The catalog only changes sampling probabilities: a stale or incomplete catalog costs noise, never bias.
 */
internal class LightCatalog {
    private val indexOf = HashMap<Long, Int>()
    private var records = IntArray(0)
    private var stamps = IntArray(0)
    private val free = ArrayDeque<Int>()
    private var stamp = 0

    /** Highest light index + 1 (freed indices included). */
    var count = 0
        private set
    var totalPower = 0L
        private set
    /** Changes whenever [words] would change. */
    var version = 0
        private set

    fun rebuild(forEachSection: ((sectionX: Int, sectionY: Int, sectionZ: Int, emitters: IntArray) -> Unit) -> Unit) {
        stamp++
        var changed = false
        forEachSection { sx, sy, sz, emitters ->
            var i = 0
            while (i < emitters.size) {
                val packed = emitters[i]
                val cell = packed and 0xFFF
                val x = sx * 16 + (cell and 15)
                val y = sy * 16 + ((cell shr 4) and 15)
                val z = sz * 16 + (cell shr 8)
                val level = (packed shr 12) and 15
                val key = BlockPos.asLong(x, y, z)
                val index = indexOf.getOrPut(key) { allocate().also { changed = true } }
                val base = index * 4
                val yWord = (y and 0xFFFF) or (level shl 16)
                if (records[base] != x || records[base + 1] != yWord || records[base + 2] != z || records[base + 3] != emitters[i + 1]) {
                    records[base] = x
                    records[base + 1] = yWord
                    records[base + 2] = z
                    records[base + 3] = emitters[i + 1]
                    changed = true
                }
                stamps[index] = stamp
                i += 2
            }
        }
        val removed = indexOf.entries.filter { stamps[it.value] != stamp }
        for ((key, index) in removed) {
            indexOf.remove(key)
            records.fill(0, index * 4, index * 4 + 4)
            free.addLast(index)
            changed = true
        }
        if (changed) {
            totalPower = 0L
            for (index in 0..<count) totalPower += (records[index * 4 + 1] ushr 16)
            version++
        }
    }

    private fun allocate(): Int {
        free.removeFirstOrNull()?.let { return it }
        if (count * 4 >= records.size) {
            val capacity = maxOf(256, count * 2)
            records = records.copyOf(capacity * 4)
            stamps = stamps.copyOf(capacity)
        }
        return count++
    }

    fun hashSize(): Int = Integer.highestOneBit(maxOf(indexOf.size * 2, 16) - 1) shl 1

    /** Words after the header: lights, prefix, hash. [into] must hold [wordCount]. */
    fun wordCount(): Int = count * 5 + hashSize()

    fun write(into: IntArray, offset: Int) {
        System.arraycopy(records, 0, into, offset, count * 4)
        var prefix = 0
        for (index in 0..<count) {
            prefix += records[index * 4 + 1] ushr 16
            into[offset + count * 4 + index] = prefix
        }
        val hashOffset = offset + count * 5
        val mask = hashSize() - 1
        into.fill(0, hashOffset, hashOffset + mask + 1)
        for ((_, index) in indexOf) {
            val base = index * 4
            var slot = blockHash(records[base], records[base + 1].toShort().toInt(), records[base + 2]) and mask
            while (into[hashOffset + slot] != 0) slot = (slot + 1) and mask
            into[hashOffset + slot] = index + 1
        }
    }

    companion object {
        /** Same function as `luminaBlockHash` in learned_lights_data.glsl (32-bit wrapping multiply). */
        fun blockHash(x: Int, y: Int, z: Int): Int = (x * 73856093) xor (y * 19349663) xor (z * 83492791)
    }
}

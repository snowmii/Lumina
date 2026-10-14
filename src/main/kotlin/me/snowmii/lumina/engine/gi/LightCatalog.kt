package me.snowmii.lumina.engine.gi

import net.minecraft.core.BlockPos

/**
 * Emissive block cells for learned light sampling, as GPU words (layout in `learned_lights_data.glsl`):
 * 4 words per light, an alias table over light levels (global power pick, 2 words per light), and a
 * block -> light hash, followed by six representative emission-proxy words per light.
 *
 * Light indices stay stable while a block stays emissive, so learned lists keep pointing at the same lights
 * across rebuilds; a removed light keeps its slot with level 0 (never picked) until a new light reuses it.
 * Cone and surface sampling use the catalog only as a proposal. Emission proxies guide RIS;
 * actual ray-hit geometry and emission supply the final estimate in both modes.
 */
internal class LightCatalog {
    private val indexOf = HashMap<Long, Int>()
    private var records = IntArray(0)
    private var proxies = IntArray(0)
    private var stamps = IntArray(0)
    private val free = ArrayDeque<Int>()
    private var stamp = 0
    private val surfaces = SurfaceLightCatalog()
    private var surfaceWords = IntArray(0)

    fun rebuildSurfaces(forEachSection: ((Int, Int, Int, IntArray) -> Unit) -> Unit) {
        val replacement = surfaces.build(count, indexOf,
            me.snowmii.lumina.engine.material.PbrMaterialAtlases.surfaceEmissionAtlas,
            me.snowmii.lumina.engine.material.AtlasAlphaMask.current, forEachSection)
        if (!surfaceWords.contentEquals(replacement)) {
            surfaceWords = replacement
            version++
        }
    }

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
                for (word in 0..<6) {
                    val value = emitters[i + 2 + word]
                    if (proxies[index * 6 + word] != value) {
                        proxies[index * 6 + word] = value
                        changed = true
                    }
                }
                i += 8
            }
        }
        val removed = indexOf.entries.filter { stamps[it.value] != stamp }
        for ((key, index) in removed) {
            indexOf.remove(key)
            records.fill(0, index * 4, index * 4 + 4)
            proxies.fill(0, index * 6, index * 6 + 6)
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
            proxies = proxies.copyOf(capacity * 6)
            stamps = stamps.copyOf(capacity)
        }
        return count++
    }

    fun hashSize(): Int = Integer.highestOneBit(maxOf(indexOf.size * 2, 16) - 1) shl 1

    /** Words after the header: lights, alias table, hash, emission proxies. [into] must hold [wordCount]. */
    fun wordCount(includeProxies: Boolean = false, includeSurfaces: Boolean = false): Int =
        count * (if (includeProxies) 12 else 6) + hashSize() + if (includeSurfaces) surfaceWords.size else 0

    fun write(into: IntArray, offset: Int, includeProxies: Boolean = false, includeSurfaces: Boolean = false) {
        System.arraycopy(records, 0, into, offset, count * 4)
        writeAliasTable(into, offset + count * 4)
        val hashOffset = offset + count * 6
        if (includeProxies) System.arraycopy(proxies, 0, into, hashOffset + hashSize(), count * 6)
        if (includeSurfaces) surfaceWords.copyInto(into, offset + wordCount(includeProxies))
        val mask = hashSize() - 1
        into.fill(0, hashOffset, hashOffset + mask + 1)
        for ((_, index) in indexOf) {
            val base = index * 4
            var slot = blockHash(records[base], records[base + 1].toShort().toInt(), records[base + 2]) and mask
            while (into[hashOffset + slot] != 0) slot = (slot + 1) and mask
            into[hashOffset + slot] = index + 1
        }
    }

    /** Vose alias table: light i keeps x - i < threshold[i], else alias[i]; light probability = level / total. */
    private fun writeAliasTable(into: IntArray, offset: Int) {
        if (count == 0 || totalPower <= 0L) {
            into.fill(0, offset, offset + count * 2)
            return
        }
        val scaled = DoubleArray(count) { (records[it * 4 + 1] ushr 16) * count.toDouble() / totalPower }
        val small = ArrayDeque<Int>()
        val large = ArrayDeque<Int>()
        for (i in 0..<count) (if (scaled[i] < 1.0) small else large).addLast(i)
        while (small.isNotEmpty() && large.isNotEmpty()) {
            val s = small.removeLast()
            val l = large.removeLast()
            into[offset + s * 2] = scaled[s].toFloat().toRawBits()
            into[offset + s * 2 + 1] = l
            scaled[l] -= 1.0 - scaled[s]
            (if (scaled[l] < 1.0) small else large).addLast(l)
        }
        for (i in small + large) {
            into[offset + i * 2] = 1f.toRawBits()
            into[offset + i * 2 + 1] = i
        }
    }

    companion object {
        /** Same function as `luminaBlockHash` in learned_lights_data.glsl (32-bit wrapping multiply). */
        fun blockHash(x: Int, y: Int, z: Int): Int = (x * 73856093) xor (y * 19349663) xor (z * 83492791)
    }
}

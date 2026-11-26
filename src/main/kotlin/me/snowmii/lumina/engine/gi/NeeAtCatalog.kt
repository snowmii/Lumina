package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.accel.emitterCell
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

internal fun sectionNeeAtTriangles(accel: SectionAccelArrays): IntArray {
    var candidates = 0
    for (triangle in 0..<accel.triangleCount) {
        val emission = TriangleRecord.emission(accel.attrs, accel.recordOffset(triangle))
        if (emission != 0f && emission.isFinite()) candidates++
    }
    if (candidates == 0) return IntArray(0)
    val out = IntArray(candidates * NeeAtCatalog.TRIANGLE_WORDS)
    var cursor = 0
    for (triangle in 0..<accel.triangleCount) {
        val attr = accel.recordOffset(triangle)
        val emission = TriangleRecord.emission(accel.attrs, attr)
        if (emission == 0f || !emission.isFinite()) continue
        val base = triangle * 9
        val cell = emitterCell(accel.vertices, base)
        if (cell < 0) continue
        val v = accel.vertices
        val e1x = v[base + 3] - v[base]; val e1y = v[base + 4] - v[base + 1]; val e1z = v[base + 5] - v[base + 2]
        val e2x = v[base + 6] - v[base]; val e2y = v[base + 7] - v[base + 1]; val e2z = v[base + 8] - v[base + 2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val area = 0.5f * sqrt(nx * nx + ny * ny + nz * nz)
        if (!area.isFinite() || area <= 1e-10f) continue
        val tint = TriangleRecord.tint(accel.attrs, attr)
        val luminance = 0.2126f * TriangleRecord.unpackUnorm8(tint, 0) +
            0.7152f * TriangleRecord.unpackUnorm8(tint, 1) + 0.0722f * TriangleRecord.unpackUnorm8(tint, 2)
        val power = (area * abs(emission) * maxOf(luminance, 1e-4f)).pow(0.8f)
        out[cursor + 3] = cell
        for (axis in 0..2) {
            out[cursor + 4 + axis] = v[base + axis].toRawBits()
            out[cursor + 8 + axis] = (v[base + 3 + axis] - v[base + axis]).toRawBits()
            out[cursor + 12 + axis] = (v[base + 6 + axis] - v[base + axis]).toRawBits()
        }
        out[cursor + 7] = emission.toRawBits()
        out[cursor + 11] = tint
        out[cursor + 15] = area.toRawBits()
        val sharedSecond = accel.sharedSecond(triangle)
        for (corner in 0..2) {
            val uv = TriangleRecord.packedUv(accel.attrs, attr, corner, sharedSecond)
            out[cursor + UV_WORD + corner * 2] = TriangleRecord.u(uv).toRawBits()
            out[cursor + UV_WORD + corner * 2 + 1] = TriangleRecord.v(uv).toRawBits()
        }
        val layer = TriangleRecord.flags(accel.attrs, attr) and TriangleRecord.LAYER_MASK
        out[cursor + NeeAtCatalog.CUTOUT_WORD] = if (layer == TriangleRecord.LAYER_CUTOUT) 1 else 0
        out[cursor + 23] = power.toRawBits()
        cursor += NeeAtCatalog.TRIANGLE_WORDS
    }
    return if (cursor == out.size) out else out.copyOf(cursor)
}

private const val UV_WORD = 16

internal class NeeAtCatalog(
    val words: IntArray,
    val triangleCount: Int,
    val hashSize: Int,
    val power: Float,
    val wordCount: Int = words.size,
    private val spans: List<SectionSpan> = emptyList(),
) {
    /** One section's lights at `[first, first + count)`; [source] is the section's capture array, compared by identity. */
    internal class SectionSpan(val x: Int, val y: Int, val z: Int, val source: IntArray, val count: Int, val first: Int) {
        val key: Long get() = SectionPos.asLong(x, y, z)
    }

    val lightCount: Int get() = triangleCount + DISTANT_LIGHTS

    fun sameWords(other: NeeAtCatalog): Boolean =
        java.util.Arrays.equals(words, 0, wordCount, other.words, 0, other.wordCount)

    class Workspace {
        private var words = IntArray(0)
        internal val remapIndex = Long2IntOpenHashMap().apply { defaultReturnValue(NO_LIGHT) }
        internal val spanIndex = Long2ObjectOpenHashMap<SectionSpan>()

        fun storage(required: Int): IntArray {
            if (words.size < required) {
                words = IntArray(maxOf(required, minOf(words.size + words.size / 2, capacityWords(MAX_TRIANGLES).toInt())))
            }
            return words
        }
    }

    companion object {
        const val TRIANGLE_WORDS = 28
        const val CUTOUT_WORD = 22
        const val ENVIRONMENT_NODES = 88
        const val DISTANT_LIGHTS = ENVIRONMENT_NODES + 1
        const val MAX_TRIANGLES = 262_144 - DISTANT_LIGHTS

        fun build(
            workspace: Workspace? = null,
            forEachSection: ((Int, Int, Int, IntArray) -> Unit) -> Unit,
        ): NeeAtCatalog {
            val sections = ArrayList<SectionSpan>()
            var count = 0
            forEachSection { x, y, z, triangles ->
                require(triangles.size % TRIANGLE_WORDS == 0)
                val take = minOf(triangles.size / TRIANGLE_WORDS, MAX_TRIANGLES - count)
                if (take > 0) {
                    sections += SectionSpan(x, y, z, triangles, take, count)
                    count += take
                }
            }
            val hashSize = hashSize(count)
            val hashBase = count * TRIANGLE_WORDS
            val capacity = hashBase + hashSize + count * MAX_CELLS * 2
            val words = workspace?.storage(capacity) ?: IntArray(capacity)
            words.fill(0, hashBase, hashBase + hashSize)
            var offset = 0
            var totalPower = 0.0
            for (section in sections) {
                val end = offset + section.count * TRIANGLE_WORDS
                section.source.copyInto(words, offset, endIndex = end - offset)
                while (offset < end) {
                    words[offset] = section.x
                    words[offset + 1] = section.y
                    words[offset + 2] = section.z
                    totalPower += Float.fromBits(words[offset + 23])
                    offset += TRIANGLE_WORDS
                }
            }
            var entries = 0
            val e1 = FloatArray(3)
            val e2 = FloatArray(3)
            val n = FloatArray(3)
            val low = IntArray(3)
            val high = IntArray(3)
            for (i in 0..<count) {
                val b = i * TRIANGLE_WORDS
                for (axis in 0..2) {
                    e1[axis] = Float.fromBits(words[b + 8 + axis])
                    e2[axis] = Float.fromBits(words[b + 12 + axis])
                }
                n[0] = e1[1] * e2[2] - e1[2] * e2[1]
                n[1] = e1[2] * e2[0] - e1[0] * e2[2]
                n[2] = e1[0] * e2[1] - e1[1] * e2[0]
                val scale = CELL_PUSH / sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
                for (axis in 0..2) {
                    val v0 = Float.fromBits(words[b + 4 + axis])
                    val lo = v0 + minOf(0f, e1[axis], e2[axis]) - abs(n[axis] * scale)
                    val hi = v0 + maxOf(0f, e1[axis], e2[axis]) + abs(n[axis] * scale)
                    low[axis] = words[b + axis] * 16 + floor(lo).toInt()
                    high[axis] = words[b + axis] * 16 + floor(hi).toInt()
                }
                if ((high[0] - low[0] + 1) * (high[1] - low[1] + 1) * (high[2] - low[2] + 1) > MAX_CELLS) {
                    val cell = words[b + 3]
                    low[0] = words[b] * 16 + (cell and 15); low[1] = words[b + 1] * 16 + ((cell ushr 4) and 15)
                    low[2] = words[b + 2] * 16 + (cell ushr 8)
                    low.copyInto(high)
                }
                for (x in low[0]..high[0]) for (y in low[1]..high[1]) for (z in low[2]..high[2]) {
                    val head = hashBase + (hash(x, y, z) and (hashSize - 1))
                    val e = hashBase + hashSize + entries * 2
                    words[e] = i + 1
                    words[e + 1] = words[head]
                    words[head] = ++entries
                }
            }
            val used = hashBase + hashSize + entries * 2
            val data = if (workspace == null) words.copyOf(used) else words
            return NeeAtCatalog(data, count, hashSize, totalPower.toFloat(), used, sections)
        }

        const val MAX_CELLS = 8
        private const val CELL_PUSH = 0.01f
        fun hashSize(lights: Int): Int = Integer.highestOneBit(maxOf(lights * 2, 16) - 1) shl 1
        fun capacityWords(lights: Int): Long = lights.toLong() * (TRIANGLE_WORDS + MAX_CELLS * 2) + hashSize(lights)

        fun hash(x: Int, y: Int, z: Int): Int = (x * 73856093) xor (y * 19349663) xor (z * 83492791)

        /**
         * Maps each previous light index to its index in [next], or [NO_LIGHT]. Sections whose capture array is
         * unchanged map by offset; only rebuilt sections match triangles by content.
         */
        fun remap(previous: NeeAtCatalog, next: NeeAtCatalog, workspace: Workspace = Workspace()): IntArray {
            if (previous.triangleCount == 0) return IntArray(0)
            val result = IntArray(previous.triangleCount) { NO_LIGHT }
            val spans = workspace.spanIndex
            spans.clear()
            for (span in next.spans) spans.put(span.key, span)
            val index = workspace.remapIndex
            for (old in previous.spans) {
                val fresh = spans.get(old.key) ?: continue
                if (fresh.source === old.source) {
                    for (i in 0..<minOf(old.count, fresh.count)) result[old.first + i] = fresh.first + i + DISTANT_LIGHTS
                    continue
                }
                index.clear()
                for (i in fresh.first + fresh.count - 1 downTo fresh.first) {
                    index.put(key(next.words, i * TRIANGLE_WORDS), i + DISTANT_LIGHTS)
                }
                for (i in old.first..<old.first + old.count) result[i] = index.get(key(previous.words, i * TRIANGLE_WORDS))
            }
            spans.clear()
            return result
        }

        private fun key(words: IntArray, b: Int): Long {
            var h = -0x340d631b7bdddcdbL
            for (offset in KEY_WORDS) h = (h xor (words[b + offset].toLong() and 0xffffffffL)) * 0x100000001b3L
            return h
        }

        private val KEY_WORDS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 13, 14)
        const val NO_LIGHT = 0x7fffffff
    }
}

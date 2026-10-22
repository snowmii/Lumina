package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.accel.emitterCell
import me.snowmii.lumina.engine.geometry.TriangleRecord
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

/** Immutable, section-local emissive triangles. Built on capture workers, never from borrowed mesh data. */
internal fun sectionNeeAtTriangles(accel: SectionAccelArrays): IntArray {
    var candidates = 0
    for (triangle in 0..<accel.triangleCount) {
        val emission = Float.fromBits(accel.attrs[triangle * TriangleRecord.UINTS + 7])
        if (emission != 0f && emission.isFinite()) candidates++
    }
    if (candidates == 0) return IntArray(0)
    val out = IntArray(candidates * NeeAtCatalog.TRIANGLE_WORDS)
    var cursor = 0
    for (triangle in 0..<accel.triangleCount) {
        val attr = triangle * TriangleRecord.UINTS
        val emission = Float.fromBits(accel.attrs[attr + 7])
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
        val tint = accel.attrs[attr + 11]
        val luminance = 0.2126f * TriangleRecord.unpackUnorm8(tint, 0) +
            0.7152f * TriangleRecord.unpackUnorm8(tint, 1) + 0.0722f * TriangleRecord.unpackUnorm8(tint, 2)
        // RTXPT ComputeWeight: flux ^ 0.8. Textures affect the proposal only; the ray hit evaluates emission.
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
        for (uv in 0..<6) out[cursor + 16 + uv] = accel.attrs[attr + uv]
        out[cursor + 23] = power.toRawBits()
        cursor += NeeAtCatalog.TRIANGLE_WORDS
    }
    return if (cursor == out.size) out else out.copyOf(cursor)
}

/** Exact triangle proposals and a cell hash for complementary BSDF-hit MIS. Sun and sky quads precede triangles. */
internal class NeeAtCatalog(val words: IntArray, val triangleCount: Int, val hashSize: Int, val power: Float) {
    val lightCount: Int get() = triangleCount + DISTANT_LIGHTS

    companion object {
        const val TRIANGLE_WORDS = 28
        const val ENVIRONMENT_NODES = 88 // 4x4 base, 24 quadtree subdivisions: 16 + 24*3
        const val DISTANT_LIGHTS = ENVIRONMENT_NODES + 1
        const val MAX_TRIANGLES = 262_144 - DISTANT_LIGHTS

        fun build(forEachSection: ((Int, Int, Int, IntArray) -> Unit) -> Unit): NeeAtCatalog {
            val sections = ArrayList<IntArray>()
            var count = 0
            var totalPower = 0.0
            forEachSection { x, y, z, triangles ->
                require(triangles.size % TRIANGLE_WORDS == 0)
                val take = minOf(triangles.size / TRIANGLE_WORDS, MAX_TRIANGLES - count)
                if (take > 0) {
                    val copy = triangles.copyOf(take * TRIANGLE_WORDS)
                    for (i in 0..<take) {
                        val b = i * TRIANGLE_WORDS
                        copy[b] = x; copy[b + 1] = y; copy[b + 2] = z
                        totalPower += Float.fromBits(copy[b + 23])
                    }
                    sections += copy
                    count += take
                }
            }
            val hashSize = hashSize(count)
            val hashBase = count * TRIANGLE_WORDS
            val words = IntArray(hashBase + hashSize + count * MAX_CELLS * 2)
            var offset = 0
            for (section in sections) { section.copyInto(words, offset); offset += section.size }
            // Cell hash for BSDF-hit MIS: heads, then (light + 1, next entry + 1) pairs. A triangle is listed
            // in every block a hit on it can resolve to (the shader pushes the hit 0.01 behind its normal),
            // so offset plants and faces on block edges are found without searching further.
            var entries = 0
            for (i in 0..<count) {
                val b = i * TRIANGLE_WORDS
                val e1 = FloatArray(3) { Float.fromBits(words[b + 8 + it]) }
                val e2 = FloatArray(3) { Float.fromBits(words[b + 12 + it]) }
                val n = floatArrayOf(e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2], e1[0] * e2[1] - e1[1] * e2[0])
                val scale = CELL_PUSH / sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
                val low = IntArray(3)
                val high = IntArray(3)
                for (axis in 0..2) {
                    val v0 = Float.fromBits(words[b + 4 + axis])
                    val lo = v0 + minOf(0f, e1[axis], e2[axis]) - abs(n[axis] * scale)
                    val hi = v0 + maxOf(0f, e1[axis], e2[axis]) + abs(n[axis] * scale)
                    low[axis] = words[b + axis] * 16 + floor(lo).toInt()
                    high[axis] = words[b + axis] * 16 + floor(hi).toInt()
                }
                // ponytail: a triangle spanning more than MAX_CELLS blocks keeps only its centroid cell;
                // block models never do, and its other hits then keep full emission weight.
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
            return NeeAtCatalog(words.copyOf(hashBase + hashSize + entries * 2), count, hashSize, totalPower.toFloat())
        }

        const val MAX_CELLS = 8
        private const val CELL_PUSH = 0.01f
        fun hashSize(lights: Int): Int = Integer.highestOneBit(maxOf(lights * 2, 16) - 1) shl 1
        /** Upper bound of [words] for a catalog of [lights] triangles. */
        fun capacityWords(lights: Int): Long = lights.toLong() * (TRIANGLE_WORDS + MAX_CELLS * 2) + hashSize(lights)

        fun hash(x: Int, y: Int, z: Int): Int = (x * 73856093) xor (y * 19349663) xor (z * 83492791)

        /**
         * Old light index -> new light index (or [NO_LIGHT]) for each old triangle, so feedback history
         * survives a rebuild instead of being discarded. A key collision only misdirects a sampling hint.
         */
        fun remap(previous: NeeAtCatalog, next: NeeAtCatalog): IntArray {
            val index = HashMap<Long, Int>(next.triangleCount * 2)
            for (i in next.triangleCount - 1 downTo 0) index[key(next.words, i * TRIANGLE_WORDS)] = i
            return IntArray(previous.triangleCount) { i ->
                index[key(previous.words, i * TRIANGLE_WORDS)]?.let { it + DISTANT_LIGHTS } ?: NO_LIGHT
            }
        }

        // Section, cell, emission and exact geometry; the hash links (22, 24) and baked words differ per build.
        private fun key(words: IntArray, b: Int): Long {
            var h = -0x340d631b7bdddcdbL
            for (offset in KEY_WORDS) h = (h xor (words[b + offset].toLong() and 0xffffffffL)) * 0x100000001b3L
            return h
        }

        private val KEY_WORDS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 13, 14)
        const val NO_LIGHT = 0x7fffffff
    }
}

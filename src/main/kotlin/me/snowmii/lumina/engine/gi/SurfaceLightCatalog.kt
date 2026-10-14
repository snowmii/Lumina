package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.material.AtlasAlphaMask
import me.snowmii.lumina.engine.material.SurfaceEmissionAtlas
import net.minecraft.core.BlockPos
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** Shared texel aliases and per-light face aliases. All offsets are relative to this payload. */
internal class SurfaceLightCatalog {
    private var atlas: WeakReference<SurfaceEmissionAtlas>? = null
    private var alpha: WeakReference<AtlasAlphaMask>? = null
    private val distributions = HashMap<List<Int>, IntArray>()

    fun build(
        count: Int,
        indexOf: Map<Long, Int>,
        emission: SurfaceEmissionAtlas,
        opacity: AtlasAlphaMask,
        forEachSection: ((Int, Int, Int, IntArray) -> Unit) -> Unit,
    ): IntArray {
        if (atlas?.get() !== emission || alpha?.get() !== opacity) {
            distributions.clear()
            atlas = WeakReference(emission)
            alpha = WeakReference(opacity)
        }
        val faces = Array(count) { ArrayList<IntArray>() }
        val used = LinkedHashMap<List<Int>, IntArray>()
        forEachSection { sx, sy, sz, records ->
            for (b in records.indices step 15) {
                val cell = records[b]
                val key = BlockPos.asLong(sx * 16 + (cell and 15), sy * 16 + ((cell shr 4) and 15), sz * 16 + (cell shr 8))
                val index = indexOf[key] ?: continue
                val uv = records.copyOfRange(b + 10, b + 14)
                // Positive mesh emission ignores the material emission map, just like the hit shader.
                val mapped = Float.fromBits(records[b + 14]) < 0f
                val textureKey = uv.toList() + if (mapped) 1 else 0
                val distribution = distributions[textureKey] ?: distribution(uv, mapped, emission, opacity)?.also {
                    // Bounded identity cache; no atlas snapshot survives a resource reload.
                    if (distributions.size < 4096) distributions[textureKey] = it
                } ?: continue
                used[textureKey] = distribution
                faces[index].add(records.copyOfRange(b + 1, b + 15))
            }
        }
        val faceWords = faces.sumOf { it.size } * 22
        var end = count * 2 + faceWords
        val offsets = HashMap<List<Int>, Int>()
        for ((key, distribution) in used) {
            offsets[key] = end
            end += distribution.size
        }
        val out = IntArray(end)
        var cursor = count * 2
        for (light in faces.indices) {
            out[light * 2] = cursor
            out[light * 2 + 1] = faces[light].size
            val weights = DoubleArray(faces[light].size)
            for ((i, face) in faces[light].withIndex()) {
                face.copyInto(out, cursor, 0, 9)
                val key = face.slice(9..12) + if (Float.fromBits(face[13]) < 0f) 1 else 0
                val distribution = used.getValue(key)
                out[cursor + 9] = offsets.getValue(key) or (if (distribution[10] == 0) Int.MIN_VALUE else 0)
                val encoded = Float.fromBits(face[13])
                val u = DoubleArray(3) { Float.fromBits(face[3 + it]).toDouble() }
                val v = DoubleArray(3) { Float.fromBits(face[6 + it]).toDouble() }
                val n = DoubleArray(3) { u[(it + 1) % 3] * v[(it + 2) % 3] - u[(it + 2) % 3] * v[(it + 1) % 3] }
                val det = n.sumOf { it * it }
                val uu = u.sumOf { it * it }; val vv = v.sumOf { it * it }
                val uv = u.indices.sumOf { u[it] * v[it] }
                for (axis in 0..2) {
                    out[cursor + 11 + axis] = n[axis].toFloat().toRawBits()
                    out[cursor + 14 + axis] = ((u[axis] * vv - v[axis] * uv) / det).toFloat().toRawBits()
                    out[cursor + 17 + axis] = ((v[axis] * uu - u[axis] * uv) / det).toFloat().toRawBits()
                }
                weights[i] = sqrt(det) * (if (encoded > 0f) encoded else 1f) *
                    Float.fromBits(distribution[11])
                cursor += 22
            }
            // Position-independent flux weights: one O(1) pick, no receiver-dependent face scan.
            val alias = alias(weights)
            val base = out[light * 2]
            for (i in weights.indices) {
                out[base + i * 22 + 10] = alias[i * 3 + 2]
                out[base + i * 22 + 20] = alias[i * 3]
                out[base + i * 22 + 21] = alias[i * 3 + 1]
            }
        }
        for ((key, distribution) in used) distribution.copyInto(out, offsets.getValue(key))
        return out
    }

    /** UV-clipped atlas texels: probability is emission * coverage * texel's actual proposal area. */
    private fun distribution(uv: IntArray, mapped: Boolean, atlas: SurfaceEmissionAtlas, alpha: AtlasAlphaMask): IntArray? {
        if (atlas.width <= 0 || atlas.height <= 0) return null
        val u0 = Float.fromBits(uv[0]); val v0 = Float.fromBits(uv[1])
        val u1 = Float.fromBits(uv[2]); val v1 = Float.fromBits(uv[3])
        if (!(u0 >= 0f && v0 >= 0f && u1 <= 1f && v1 <= 1f && u1 > u0 && v1 > v0)) return null
        val x0 = floor(u0 * atlas.width).toInt(); val y0 = floor(v0 * atlas.height).toInt()
        val nx = ceil(u1 * atlas.width).toInt() - x0; val ny = ceil(v1 * atlas.height).toInt() - y0
        if (nx <= 0 || ny <= 0 || nx.toLong() * ny > 4096) return null
        val mass = DoubleArray(nx * ny)
        var total = 0.0
        var firstLevel = -1.0
        var uniform = true
        for (y in 0..<ny) for (x in 0..<nx) {
            val ax = x0 + x; val ay = y0 + y
            val level = if (mapped) (atlas.pixels[ax + ay * atlas.width].toInt() and 255) / 255.0 else 1.0
            val opacity = alpha.opacity(ax, ay)
            val coverage = if (opacity == AtlasAlphaMask.DYNAMIC_ALPHA) 1.0 else opacity / 255.0
            val value = level * coverage
            if (firstLevel < 0.0) firstLevel = value else if (value != firstLevel) uniform = false
            val width = minOf(u1.toDouble(), (ax + 1.0) / atlas.width) - maxOf(u0.toDouble(), ax.toDouble() / atlas.width)
            val height = minOf(v1.toDouble(), (ay + 1.0) / atlas.height) - maxOf(v0.toDouble(), ay.toDouble() / atlas.height)
            mass[x + y * nx] = level * coverage * width * height
            total += mass[x + y * nx]
        }
        if (!(total > 0.0)) return null
        // Uniform emission/coverage is a uniform rectangle, even with partially clipped edge texels.
        // Zero texel count lets the shader skip every texture-descriptor and alias read.
        val out = IntArray(13 + if (uniform) 0 else mass.size * 3)
        uv.copyInto(out)
        out[4] = x0; out[5] = y0; out[6] = nx; out[7] = ny
        out[8] = atlas.width; out[9] = atlas.height
        out[10] = if (uniform) 0 else mass.size
        out[11] = (total / ((u1 - u0).toDouble() * (v1 - v0))).toFloat().toRawBits()
        if (!uniform) alias(mass).copyInto(out, 13)
        return out
    }

    /** Interleaved threshold, alternate, induced PDF. No unused CDF on the GPU. */
    private fun alias(mass: DoubleArray): IntArray {
        val out = IntArray(mass.size * 3)
        val total = mass.sum()
        val scaled = DoubleArray(mass.size) { mass[it] / total * mass.size }
        val small = ArrayDeque<Int>()
        val large = ArrayDeque<Int>()
        for (i in scaled.indices) {
            if (scaled[i] < 1.0) small.addLast(i) else large.addLast(i)
        }
        while (small.isNotEmpty() && large.isNotEmpty()) {
            val low = small.removeLast()
            val high = large.removeLast()
            out[low * 3] = scaled[low].toFloat().toRawBits()
            out[low * 3 + 1] = high
            scaled[high] += scaled[low] - 1.0
            if (scaled[high] < 1.0) small.addLast(high) else large.addLast(high)
        }
        for (i in small + large) {
            out[i * 3] = 1f.toRawBits()
            out[i * 3 + 1] = i
        }
        // Use the uploaded (rounded) alias thresholds on both sides of MIS, rather than assuming
        // their induced distribution is exactly the unrounded input. Direct masses save a PDF load.
        val aliasMass = DoubleArray(mass.size)
        for (i in mass.indices) {
            val threshold = Float.fromBits(out[i * 3]).toDouble()
            aliasMass[i] += threshold / mass.size
            aliasMass[out[i * 3 + 1]] += (1.0 - threshold) / mass.size
        }
        for (i in mass.indices) out[i * 3 + 2] = aliasMass[i].toFloat().toRawBits()
        return out
    }
}

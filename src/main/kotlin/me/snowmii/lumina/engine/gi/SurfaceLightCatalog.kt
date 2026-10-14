package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.material.AtlasAlphaMask
import me.snowmii.lumina.engine.material.SurfaceEmissionAtlas
import net.minecraft.core.BlockPos
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.floor

/** Shared texture CDFs, plus affine proposal faces per light. All offsets are relative to this payload. */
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
        val faceWords = faces.sumOf { it.size } * 11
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
            for (face in faces[light]) {
                face.copyInto(out, cursor, 0, 9)
                val key = face.slice(9..12) + if (Float.fromBits(face[13]) < 0f) 1 else 0
                out[cursor + 9] = offsets.getValue(key)
                val encoded = Float.fromBits(face[13])
                out[cursor + 10] = (if (encoded > 0f) encoded else 1f).toRawBits()
                cursor += 11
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
        for (y in 0..<ny) for (x in 0..<nx) {
            val ax = x0 + x; val ay = y0 + y
            val level = if (mapped) (atlas.pixels[ax + ay * atlas.width].toInt() and 255) / 255.0 else 1.0
            val opacity = alpha.opacity(ax, ay)
            val coverage = if (opacity == AtlasAlphaMask.DYNAMIC_ALPHA) 1.0 else opacity / 255.0
            val width = minOf(u1.toDouble(), (ax + 1.0) / atlas.width) - maxOf(u0.toDouble(), ax.toDouble() / atlas.width)
            val height = minOf(v1.toDouble(), (ay + 1.0) / atlas.height) - maxOf(v0.toDouble(), ay.toDouble() / atlas.height)
            mass[x + y * nx] = level * coverage * width * height
            total += mass[x + y * nx]
        }
        if (!(total > 0.0)) return null
        val out = IntArray(12 + mass.size + 1)
        uv.copyInto(out)
        out[4] = x0; out[5] = y0; out[6] = nx; out[7] = ny
        out[8] = atlas.width; out[9] = atlas.height
        out[10] = mass.size
        out[11] = (total / ((u1 - u0).toDouble() * (v1 - v0))).toFloat().toRawBits()
        var cumulative = 0.0
        for (i in mass.indices) {
            cumulative += mass[i]
            out[13 + i] = (cumulative / total).toFloat().toRawBits()
        }
        out[out.lastIndex] = 1f.toRawBits()
        return out
    }
}

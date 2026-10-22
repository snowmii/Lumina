package me.snowmii.lumina.engine.geometry

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 48-byte packed per-triangle hit record consumed by `include/triangle_record.glsl`.
 *
 * ```
 * uvec4 uv01:    u0, v0, u1, v1                      (float bits)
 * uvec4 uv2Meta: u2, v2, flags, encoded emission     (float bits except flags)
 * uvec4 frame:   snorm16 n.xy | n.z,spare | spare ; unorm8 tint rgb
 * ```
 * Three aligned 16-byte loads replace the previous 19 scalar floats (76 bytes, 4-byte aligned).
 */
object TriangleRecord {
    const val UINTS = 12
    const val BYTES = UINTS * Int.SIZE_BYTES
    /** Device alignment required by `buffer_reference_align = 16`. */
    const val DEVICE_ALIGNMENT = 16L

    const val LAYER_SOLID = 0
    const val LAYER_TRANSLUCENT = 1
    const val LAYER_CUTOUT = 2
    const val LAYER_MASK = 3
    const val FLAG_TILED = 4
    const val FLAG_LEFT_HANDED = 8
    const val FLAG_PLACEMENT_SHADING = 16
    const val FLAG_TANGENT = 1 shl 12



    fun layerOf(translucent: Boolean, cutout: Boolean): Int = when {
        cutout -> LAYER_CUTOUT
        translucent -> LAYER_TRANSLUCENT
        else -> LAYER_SOLID
    }

    /** Legacy float layer encoding (0 solid, 1 translucent, 2 cutout) to record layer bits. */
    fun layerOf(encoded: Float): Int = when {
        encoded > 1.5f -> LAYER_CUTOUT
        encoded > 0.5f -> LAYER_TRANSLUCENT
        else -> LAYER_SOLID
    }

    fun write(
        out: IntArray,
        base: Int,
        layer: Int,
        u0: Float, v0: Float,
        u1: Float, v1: Float,
        u2: Float, v2: Float,
        nx: Float, ny: Float, nz: Float,
        handedness: Float = 1f,
        emissionLevel: Float = 0f,
        tintR: Float = 1f, tintG: Float = 1f, tintB: Float = 1f,
    ) {
        var flags = layer and LAYER_MASK
        if (handedness < 0f) flags = flags or FLAG_LEFT_HANDED
        out[base] = u0.toRawBits()
        out[base + 1] = v0.toRawBits()
        out[base + 2] = u1.toRawBits()
        out[base + 3] = v1.toRawBits()
        out[base + 4] = u2.toRawBits()
        out[base + 5] = v2.toRawBits()
        out[base + 6] = flags
        out[base + 7] = emissionLevel.toRawBits()
        out[base + 8] = packSnorm2x16(nx, ny)
        out[base + 9] = packSnorm2x16(nz, 0f)
        out[base + 10] = 0
        out[base + 11] = packUnorm4x8(tintR, tintG, tintB, 0f)
    }

    /** Solid faces use the spare halfwords for their UV tangent. */
    fun writeTangent(out: IntArray, base: Int, positionsAndUvs: FloatArray, p: Int) {
        if (out[base + 6] and LAYER_MASK != LAYER_SOLID) return
        val du1 = positionsAndUvs[p + 11] - positionsAndUvs[p + 9]
        val dv1 = positionsAndUvs[p + 12] - positionsAndUvs[p + 10]
        val du2 = positionsAndUvs[p + 13] - positionsAndUvs[p + 9]
        val dv2 = positionsAndUvs[p + 14] - positionsAndUvs[p + 10]
        val determinant = du1 * dv2 - dv1 * du2
        if (determinant == 0f || !determinant.isFinite()) return
        val sign = if (determinant < 0f) -1f else 1f
        val tx = ((positionsAndUvs[p + 3] - positionsAndUvs[p]) * dv2 -
            (positionsAndUvs[p + 6] - positionsAndUvs[p]) * dv1) * sign
        val ty = ((positionsAndUvs[p + 4] - positionsAndUvs[p + 1]) * dv2 -
            (positionsAndUvs[p + 7] - positionsAndUvs[p + 1]) * dv1) * sign
        val tz = ((positionsAndUvs[p + 5] - positionsAndUvs[p + 2]) * dv2 -
            (positionsAndUvs[p + 8] - positionsAndUvs[p + 2]) * dv1) * sign
        val length = sqrt(tx * tx + ty * ty + tz * tz)
        if (length <= 0f || !length.isFinite()) return
        out[base + 6] = out[base + 6] or FLAG_TANGENT or (if (sign < 0f) FLAG_LEFT_HANDED else 0)
        out[base + 9] = (out[base + 9] and 0xFFFF) or (packSnorm2x16(0f, tx / length) and -0x10000)
        out[base + 10] = packSnorm2x16(ty / length, tz / length)
    }

    /** Direct geometric normal from triangle edge cross product. */
    fun geometricNormal(
        p0x: Float, p0y: Float, p0z: Float,
        p1x: Float, p1y: Float, p1z: Float,
        p2x: Float, p2y: Float, p2z: Float,
        out: FloatArray,
    ) {
        val e1x = p1x - p0x
        val e1y = p1y - p0y
        val e1z = p1z - p0z
        val e2x = p2x - p0x
        val e2y = p2y - p0y
        val e2z = p2z - p0z
        var nx = e1y * e2z - e1z * e2y
        var ny = e1z * e2x - e1x * e2z
        var nz = e1x * e2y - e1y * e2x
        val nLen = sqrt(nx * nx + ny * ny + nz * nz)
        if (nLen > 1e-8f) {
            val inv = 1f / nLen
            out[0] = nx * inv
            out[1] = ny * inv
            out[2] = nz * inv
        } else {
            out[0] = 0f
            out[1] = 1f
            out[2] = 0f
        }
    }


    /** GLSL `packSnorm2x16`: round(clamp(v, -1, 1) * 32767), x in the low half. */
    fun packSnorm2x16(x: Float, y: Float): Int {
        val lo = (x.coerceIn(-1f, 1f) * 32767f).roundToInt() and 0xFFFF
        val hi = (y.coerceIn(-1f, 1f) * 32767f).roundToInt() and 0xFFFF
        return lo or (hi shl 16)
    }

    fun unpackSnorm16(word: Int, high: Boolean): Float {
        val bits = if (high) (word ushr 16) else (word and 0xFFFF)
        val signed = bits.toShort().toInt()
        return (signed / 32767f).coerceIn(-1f, 1f)
    }

    /** GLSL `packUnorm4x8`: round(clamp(v, 0, 1) * 255), x in the lowest byte. */
    fun packUnorm4x8(x: Float, y: Float, z: Float, w: Float): Int =
        unorm8(x) or (unorm8(y) shl 8) or (unorm8(z) shl 16) or (unorm8(w) shl 24)

    fun unpackUnorm8(word: Int, byte: Int): Float = ((word ushr (byte * 8)) and 0xFF) / 255f

    private fun unorm8(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).roundToInt()

}

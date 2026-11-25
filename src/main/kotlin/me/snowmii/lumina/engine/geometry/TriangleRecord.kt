package me.snowmii.lumina.engine.geometry

import kotlin.math.roundToInt
import kotlin.math.sqrt

object TriangleRecord {
    const val UINTS = 12
    const val BYTES = UINTS * Int.SIZE_BYTES
    const val DEVICE_ALIGNMENT = 16L
    internal const val FLAGS_WORD = 6

    const val LAYER_SOLID = 0
    const val LAYER_TRANSLUCENT = 1
    const val LAYER_CUTOUT = 2
    const val LAYER_MASK = 3
    const val FLAG_TILED = 4
    const val FLAG_LEFT_HANDED = 8
    const val FLAG_GLASS_SEAM = 16
    const val FLAG_THIN = 32
    const val FLAG_TANGENT = 1 shl 12
    const val FLAG_MEDIA_DIFFER = 1 shl 6
    const val FLAG_REFLECTIVE = 1 shl 7
    const val THICKNESS_SHIFT = 8
    const val THICKNESS_MASK = 15 shl THICKNESS_SHIFT
    const val THICKNESS_PANE = 1
    const val FLAG_SUBMERGED = 1 shl 13
    const val FLAG_QUAD_SECOND_TRI = 1 shl 14
    const val FLAG_WATER = 1 shl 15
    const val FACE_FLAGS_MASK = FLAG_GLASS_SEAM or FLAG_MEDIA_DIFFER or FLAG_REFLECTIVE or THICKNESS_MASK or
        FLAG_SUBMERGED or FLAG_QUAD_SECOND_TRI or FLAG_WATER
    const val RHO_SHIFT = 24
    const val RHO_FRACTION_BITS = 0

    fun layerOf(translucent: Boolean, cutout: Boolean): Int = when {
        cutout -> LAYER_CUTOUT
        translucent -> LAYER_TRANSLUCENT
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
        thin: Boolean = false,
        faceFlags: Int = 0,
        texelsPerBlock: Float = 0f,
        rainReach: Int = 0,
    ) {
        var flags = (layer and LAYER_MASK) or (faceFlags and FACE_FLAGS_MASK) or
            packRho(texelsPerBlock) or ((rainReach and 0xFF00) shl 8)
        if (handedness < 0f) flags = flags or FLAG_LEFT_HANDED
        if (thin) flags = flags or FLAG_THIN
        out[base] = u0.toRawBits()
        out[base + 1] = v0.toRawBits()
        out[base + 2] = u1.toRawBits()
        out[base + 3] = v1.toRawBits()
        out[base + 4] = u2.toRawBits()
        out[base + 5] = v2.toRawBits()
        out[base + FLAGS_WORD] = flags
        out[base + 7] = emissionLevel.toRawBits()
        out[base + 8] = packSnorm2x16(nx, ny)
        out[base + 9] = packSnorm2x16(nz, 0f)
        out[base + 10] = 0
        out[base + 11] = packUnorm4x8(tintR, tintG, tintB, 0f) or ((rainReach and 0xFF) shl 24)
    }

    fun writeTangent(out: IntArray, base: Int, positionsAndUvs: FloatArray, p: Int) {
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

    fun packRho(texelsPerBlock: Float): Int {
        if (!(texelsPerBlock > 0f)) return 0
        val fixed = (texelsPerBlock * (1 shl RHO_FRACTION_BITS)).roundToInt().coerceAtMost(0xFF)
        return fixed shl RHO_SHIFT
    }

    fun unpackRho(flags: Int): Float = (flags ushr RHO_SHIFT).toFloat() / (1 shl RHO_FRACTION_BITS)

    fun thicknessCode(flags: Int): Int = (flags and THICKNESS_MASK) ushr THICKNESS_SHIFT

    fun texelsPerBlock(positionsAndUvs: FloatArray, p: Int, atlasWidth: Int, atlasHeight: Int): Float {
        val ax = positionsAndUvs[p + 3] - positionsAndUvs[p]
        val ay = positionsAndUvs[p + 4] - positionsAndUvs[p + 1]
        val az = positionsAndUvs[p + 5] - positionsAndUvs[p + 2]
        val bx = positionsAndUvs[p + 6] - positionsAndUvs[p]
        val by = positionsAndUvs[p + 7] - positionsAndUvs[p + 1]
        val bz = positionsAndUvs[p + 8] - positionsAndUvs[p + 2]
        val cx = ay * bz - az * by
        val cy = az * bx - ax * bz
        val cz = ax * by - ay * bx
        val positionArea = sqrt(cx * cx + cy * cy + cz * cz)
        val du1 = (positionsAndUvs[p + 11] - positionsAndUvs[p + 9]) * atlasWidth
        val dv1 = (positionsAndUvs[p + 12] - positionsAndUvs[p + 10]) * atlasHeight
        val du2 = (positionsAndUvs[p + 13] - positionsAndUvs[p + 9]) * atlasWidth
        val dv2 = (positionsAndUvs[p + 14] - positionsAndUvs[p + 10]) * atlasHeight
        val texelArea = kotlin.math.abs(du1 * dv2 - dv1 * du2)
        if (!(positionArea > 1e-8f) || !texelArea.isFinite()) return 0f
        return sqrt(texelArea / positionArea)
    }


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

    fun packUnorm4x8(x: Float, y: Float, z: Float, w: Float): Int =
        unorm8(x) or (unorm8(y) shl 8) or (unorm8(z) shl 16) or (unorm8(w) shl 24)

    fun unpackUnorm8(word: Int, byte: Int): Float = ((word ushr (byte * 8)) and 0xFF) / 255f

    private fun unorm8(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).roundToInt()

}

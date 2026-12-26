package me.snowmii.lumina.scene

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

object TerrainLayout {
    const val BLOCK_ATLAS_TEXTURE_INDEX = 0
    const val WHITE_TEXTURE_INDEX = 1
    const val GEOMETRY_INFO_BYTES = 16
    const val GEOM_INDEXED_TEXTURE_BIT = 1 shl 31
    const val VERTEX_ALPHA_FLAG = 2
    const val GRAYSCALE_TEXTURE_FLAG = 4
    const val MATERIAL_TEXTURES_FLAG = 8
    const val PARTICLE_FLAG = 16
    const val DARKENS_FLAG = 32
    const val REPEAT_V_FLAG = 64
    const val REPEAT_V_SCALE = 32f
    const val UNLIT_FLAG = 128
    const val CUSTOM_INDEX_FEATURE_FLAG = 1 shl 23
    const val CUSTOM_INDEX_GEOM_MASK = CUSTOM_INDEX_FEATURE_FLAG - 1
    const val INSTANCE_MASK_OPAQUE = 0xFF
    const val INSTANCE_MASK_PROXY = 0x20
    const val INSTANCE_MASK_VIEWER = 0x80
    const val POSITION_BYTES = 12L
    const val TRIANGLE_VERTEX_BYTES = 36L
    const val SLOT_ROW_BYTES = 64
    const val MAX_PROXY_REQUESTS = 1 shl 17
}

object TriangleRecord {
    const val BYTES = 32
    const val INTS = 8
    const val FLAGS_WORD = 3
    const val NORMAL_WORD = 4
    const val TANGENT_WORD = 5
    const val TINT_WORD = 6
    const val EMISSION_WORD = 7
    const val LAYER_SOLID = 0
    const val LAYER_TRANSLUCENT = 1
    const val LAYER_CUTOUT = 2
    /** Covers what is behind it by as much as its texture says. */
    const val LAYER_BLENDED = 3
    const val LAYER_MASK = 3
    const val FLAG_LEFT_HANDED = 8
    const val FLAG_GLASS_SEAM = 16
    const val FLAG_THIN = 32
    const val THICKNESS_SHIFT = 5
    const val THICKNESS_MASK = 15 shl THICKNESS_SHIFT
    const val THICKNESS_PANE = 1
    const val MAX_THICKNESS_BLOCKS = 14
    const val RELIEF_OPEN_SHIFT = 6
    const val RELIEF_OPEN_MASK = 15 shl RELIEF_OPEN_SHIFT
    const val RELIEF_MODE_SHIFT = 10
    const val RELIEF_MODE_MASK = 3 shl RELIEF_MODE_SHIFT
    const val RELIEF_MODE_NONE = 0
    const val FLAG_TANGENT = 4096
    const val FLAG_SUBMERGED = 1 shl 13
    const val FLAG_QUAD_SECOND_TRI = 1 shl 14
    const val FLAG_WATER = 1 shl 15
    const val RAIN_SHIFT = 16
    const val FEATURE_MATERIAL_SHIFT = 4
    const val FEATURE_MATERIAL_MASK = 255
    const val FEATURE_TEXTURE_SHIFT = 16
    const val DEFAULT_LIGHT_LEVEL = 0xFF
    const val MAX_UV = 65535f / 32768f
    private const val UV_SCALE = 32768f
    private const val HALF_MASK = 0xFFFF
    private const val SOLID_FLAGS_MASK = FLAG_QUAD_SECOND_TRI or FLAG_SUBMERGED or RELIEF_OPEN_MASK or RELIEF_MODE_MASK
    private const val CUTOUT_FLAGS_MASK = FLAG_QUAD_SECOND_TRI or FLAG_SUBMERGED or FLAG_THIN
    private const val TRANSLUCENT_FLAGS_MASK =
        FLAG_QUAD_SECOND_TRI or FLAG_GLASS_SEAM or THICKNESS_MASK or FLAG_SUBMERGED or FLAG_WATER

    fun flags(records: IntArray, base: Int): Int = records[base + FLAGS_WORD]
    fun tint(records: IntArray, base: Int): Int = records[base + TINT_WORD]
    fun emission(records: IntArray, base: Int): Float = java.lang.Float.float16ToFloat(records[base + EMISSION_WORD].toShort())
    fun emitterOrdinal(records: IntArray, base: Int): Int = records[base + EMISSION_WORD] ushr 16
    fun setEmitterOrdinal(records: IntArray, base: Int, ordinal: Int) {
        records[base + EMISSION_WORD] = (records[base + EMISSION_WORD] and HALF_MASK) or ((ordinal and HALF_MASK) shl 16)
    }

    fun packEmission(level: Float): Int = java.lang.Float.floatToFloat16(level.coerceAtLeast(0f)).toInt() and HALF_MASK
    fun packFeatureMaterial(textureIndex: Int, materialFlags: Int): Int =
        (textureIndex shl FEATURE_TEXTURE_SHIFT) or ((materialFlags and FEATURE_MATERIAL_MASK) shl FEATURE_MATERIAL_SHIFT)

    fun featureTextureIndex(flags: Int): Int = flags ushr FEATURE_TEXTURE_SHIFT
    fun featureMaterialFlags(flags: Int): Int = (flags ushr FEATURE_MATERIAL_SHIFT) and FEATURE_MATERIAL_MASK
    fun u(packedUv: Int): Float = (packedUv and HALF_MASK) / UV_SCALE
    fun v(packedUv: Int): Float = (packedUv ushr 16) / UV_SCALE
    fun packedUv(records: IntArray, base: Int, corner: Int, sharedSecond: Boolean): Int {
        val uv0 = records[base]
        val uv1 = records[base + 1]
        val uv2 = records[base + 2]
        return if (!sharedSecond) when (corner) {
            0 -> uv0; 1 -> uv1; else -> uv2
        }
        else when (corner) {
            0 -> uv2; 1 -> uv0 xor uv1 xor uv2; else -> uv0
        }
    }

    fun reliefMode(flags: Int): Int =
        if ((flags and LAYER_MASK) == LAYER_SOLID) (flags and RELIEF_MODE_MASK) ushr RELIEF_MODE_SHIFT else RELIEF_MODE_NONE

    fun write(
        out: IntArray, base: Int, layer: Int,
        u0: Float, v0: Float, u1: Float, v1: Float, u2: Float, v2: Float,
        nx: Float, ny: Float, nz: Float,
        emissionLevel: Float = 0f, tintR: Float = 1f, tintG: Float = 1f, tintB: Float = 1f,
        thin: Boolean = false, faceFlags: Int = 0, rainReach: Int = 0, lightLevel: Int = DEFAULT_LIGHT_LEVEL,
    ) {
        val ml = layer and LAYER_MASK
        val allowed = when (ml) {
            LAYER_TRANSLUCENT -> TRANSLUCENT_FLAGS_MASK; LAYER_CUTOUT, LAYER_BLENDED -> CUTOUT_FLAGS_MASK; else -> SOLID_FLAGS_MASK
        }
        require((faceFlags and allowed.inv()) == 0) { "Face flags 0x${faceFlags.toString(16)} incompatible with layer $ml" }
        var f = ml or (faceFlags and allowed) or (rainReach shl RAIN_SHIFT)
        if (thin && ml != LAYER_TRANSLUCENT) f = f or FLAG_THIN
        writePackedTint(
            out,
            base,
            f,
            u0,
            v0,
            u1,
            v1,
            u2,
            v2,
            nx,
            ny,
            nz,
            (packUnorm4x8(tintR, tintG, tintB, 0f) and 0x00FFFFFF) or ((lightLevel and 0xFF) shl 24),
            emissionLevel,
        )
    }

    fun writePackedTint(
        out: IntArray, base: Int, flags: Int,
        u0: Float, v0: Float, u1: Float, v1: Float, u2: Float, v2: Float,
        nx: Float, ny: Float, nz: Float, tint: Int, emissionLevel: Float,
    ) {
        out[base] = packUv(u0, v0); out[base + 1] = packUv(u1, v1); out[base + 2] = packUv(u2, v2)
        out[base + FLAGS_WORD] = flags; out[base + NORMAL_WORD] = packDirection(nx, ny, nz)
        out[base + TANGENT_WORD] = 0; out[base + TINT_WORD] = tint; out[base + EMISSION_WORD] = packEmission(emissionLevel)
    }

    fun writeTangent(
        out: IntArray, base: Int, positions: FloatArray, a: Int, b: Int, c: Int,
        uvs: FloatArray, uvA: Int, uvB: Int, uvC: Int,
    ) {
        val du1 = uvs[uvB] - uvs[uvA]
        val dv1 = uvs[uvB + 1] - uvs[uvA + 1]
        val du2 = uvs[uvC] - uvs[uvA]
        val dv2 = uvs[uvC + 1] - uvs[uvA + 1]
        val det = du1 * dv2 - dv1 * du2
        if (det == 0f || !det.isFinite()) return
        val sign = if (det < 0f) -1f else 1f
        val tx = ((positions[b] - positions[a]) * dv2 - (positions[c] - positions[a]) * dv1) * sign
        val ty = ((positions[b + 1] - positions[a + 1]) * dv2 - (positions[c + 1] - positions[a + 1]) * dv1) * sign
        val tz = ((positions[b + 2] - positions[a + 2]) * dv2 - (positions[c + 2] - positions[a + 2]) * dv1) * sign
        val len = abs(tx) + abs(ty) + abs(tz)
        if (len <= 0f || !len.isFinite()) return
        out[base + FLAGS_WORD] = out[base + FLAGS_WORD] or FLAG_TANGENT or if (sign < 0f) FLAG_LEFT_HANDED else 0
        out[base + TANGENT_WORD] = packDirection(tx, ty, tz, len)
    }

    fun geometricNormal(
        p0x: Float,
        p0y: Float,
        p0z: Float,
        p1x: Float,
        p1y: Float,
        p1z: Float,
        p2x: Float,
        p2y: Float,
        p2z: Float,
        out: FloatArray,
    ) {
        val e1x = p1x - p0x
        val e1y = p1y - p0y
        val e1z = p1z - p0z
        val e2x = p2x - p0x
        val e2y = p2y - p0y
        val e2z = p2z - p0z
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        if (len > 1e-8f) {
            val inv = 1f / len; out[0] = nx * inv; out[1] = ny * inv; out[2] = nz * inv
        } else {
            out[0] = 0f; out[1] = 1f; out[2] = 0f
        }
    }

    fun packUv(u: Float, v: Float): Int {
        require(u in 0f..MAX_UV && v in 0f..MAX_UV) { "UV ($u, $v) outside Q1.15" }
        return (u * UV_SCALE).roundToInt() or ((v * UV_SCALE).roundToInt() shl 16)
    }

    fun packDirection(x: Float, y: Float, z: Float, len: Float = abs(x) + abs(y) + abs(z)): Int {
        val px = x / len
        val py = y / len
        return if (z >= 0f) snorm2x16(px, py)
        else snorm2x16((1f - abs(py)) * if (px < 0f) -1f else 1f, (1f - abs(px)) * if (py < 0f) -1f else 1f)
    }

    private fun snorm2x16(x: Float, y: Float) =
        ((x * Short.MAX_VALUE).roundToInt() and HALF_MASK) or (((y * Short.MAX_VALUE).roundToInt() and HALF_MASK) shl 16)

    fun packUnorm4x8(x: Float, y: Float, z: Float, w: Float): Int =
        ((x.coerceIn(0f, 1f) * 255f).roundToInt()) or
            ((y.coerceIn(0f, 1f) * 255f).roundToInt() shl 8) or
            ((z.coerceIn(0f, 1f) * 255f).roundToInt() shl 16) or
            ((w.coerceIn(0f, 1f) * 255f).roundToInt() shl 24)
}

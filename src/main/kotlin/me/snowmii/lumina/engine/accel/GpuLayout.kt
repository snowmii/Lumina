package me.snowmii.lumina.engine.accel

import org.lwjgl.vulkan.VkAccelerationStructureInstanceKHR
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Instance and geometry-table layout shared with `scene/geometry.glsl` (`GeometryInfo`, instance masks). */
internal object TerrainLayout {
    const val GEOMETRY_RECORD_BYTES = 24L
    const val TERRAIN_GEOMETRIES_PER_SLOT = 2
    const val TERRAIN_GEOMETRY_BYTES = TERRAIN_GEOMETRIES_PER_SLOT * GEOMETRY_RECORD_BYTES
    const val BLOCK_ATLAS_TEXTURE_INDEX = 0
    const val GEOMETRY_TRIANGLES_OFFSET = 0L
    const val GEOMETRY_TEXTURE_INDEX_OFFSET = 8L
    const val GEOMETRY_LIGHT_BASE_OFFSET = 12L
    const val GEOMETRY_QUAD_COUNT_OFFSET = 16L
    const val GEOMETRY_FLAGS_OFFSET = 20L
    const val INDEXED_TEXTURE_FLAG = 1
    const val VERTEX_ALPHA_FLAG = 1 shl 1
    const val GRAYSCALE_TEXTURE_FLAG = 1 shl 2
    const val MATERIAL_TEXTURES_FLAG = 1 shl 3
    const val PARTICLE_FLAG = 1 shl 4
    const val DIRECT_RADIANCE_FLAG = 1 shl 5
    const val INSTANCE_CUSTOM_INDEX_COUNT = 1 shl 23
    const val FEATURE_CUSTOM_INDEX_FLAG = 1 shl 23
    const val VERTICES_PER_TRIANGLE = 3
    const val VERTEX_BYTES = 3L * Float.SIZE_BYTES
    const val TRIANGLE_VERTEX_BYTES = VERTEX_BYTES * VERTICES_PER_TRIANGLE
    const val TERRAIN_MASK = 0x1F
    const val PROXY_MASK = 0x20
    const val GLASS_MASK = 0x40
    const val VIEWER_MASK = 0x80
    val INSTANCE_BYTES = VkAccelerationStructureInstanceKHR.SIZEOF.toLong()

    fun terrainGeometryIndex(slot: Int): Int = slot * TERRAIN_GEOMETRIES_PER_SLOT
}

object TriangleRecord {
    const val UINTS = 8
    const val BYTES = UINTS * Int.SIZE_BYTES
    const val DEVICE_ALIGNMENT = 1L * BYTES
    internal const val FLAGS_WORD = 3
    internal const val NORMAL_WORD = 4
    internal const val TANGENT_WORD = 5
    private const val TINT_WORD = 6
    private const val EMISSION_WORD = 7
    private const val UV_SCALE = 1 shl (Short.SIZE_BITS - 1)
    private const val HALF_WORD_MASK = (1 shl Short.SIZE_BITS) - 1
    private const val MAX_UV = HALF_WORD_MASK / (1f * UV_SCALE)

    const val LAYER_SOLID = 0
    const val LAYER_TRANSLUCENT = 1
    const val LAYER_CUTOUT = 2
    const val LAYER_MASK = 3
    const val FLAG_LEFT_HANDED = 8
    const val FLAG_GLASS_SEAM = 16
    const val FLAG_THIN = 32
    const val FLAG_TANGENT = 1 shl 12
    const val FLAG_MEDIA_DIFFER = 1 shl 6
    const val FLAG_REFLECTIVE = 1 shl 7
    const val THICKNESS_SHIFT = 8
    const val THICKNESS_MASK = 15 shl THICKNESS_SHIFT
    const val THICKNESS_PANE = 1
    const val FLAG_RELIEF_OPEN_NEG_U = 1 shl 6
    const val FLAG_RELIEF_OPEN_POS_U = 1 shl 7
    const val FLAG_RELIEF_OPEN_NEG_V = 1 shl 8
    const val FLAG_RELIEF_OPEN_POS_V = 1 shl 9
    const val RELIEF_OPEN_EDGES_SHIFT = 6
    const val RELIEF_OPEN_EDGES_MASK = 15 shl RELIEF_OPEN_EDGES_SHIFT
    const val RELIEF_MODE_SHIFT = 10
    const val RELIEF_MODE_MASK = 3 shl RELIEF_MODE_SHIFT
    const val RELIEF_MODE_NONE = 0
    const val RELIEF_MODE_SHARP = 1
    const val RELIEF_MODE_SMOOTH = 2
    const val FLAG_SUBMERGED = 1 shl 13
    const val FLAG_QUAD_SECOND_TRI = 1 shl 14
    const val FLAG_WATER = 1 shl 15
    const val FACE_FLAGS_MASK = FLAG_GLASS_SEAM or FLAG_MEDIA_DIFFER or FLAG_REFLECTIVE or THICKNESS_MASK or
        RELIEF_OPEN_EDGES_MASK or RELIEF_MODE_MASK or FLAG_SUBMERGED or FLAG_QUAD_SECOND_TRI or FLAG_WATER
    private const val FEATURE_MATERIAL_FLAGS_SHIFT = 4
    private const val FEATURE_MATERIAL_FLAGS_MASK = 0xFF
    private const val FEATURE_TEXTURE_SHIFT = Short.SIZE_BITS
    const val FEATURE_TEXTURE_CAPACITY = 1 shl (Int.SIZE_BITS - FEATURE_TEXTURE_SHIFT)

    fun featureMaterialBits(textureIndex: Int, materialFlags: Int): Int {
        require(textureIndex in 0..<FEATURE_TEXTURE_CAPACITY) {
            "Feature texture index $textureIndex exceeds the record field"
        }
        require(materialFlags and FEATURE_MATERIAL_FLAGS_MASK.inv() == 0) {
            "Feature material flags $materialFlags exceed the record field"
        }
        return (textureIndex shl FEATURE_TEXTURE_SHIFT) or (materialFlags shl FEATURE_MATERIAL_FLAGS_SHIFT)
    }

    fun featureTextureIndex(flags: Int): Int = flags ushr FEATURE_TEXTURE_SHIFT
    fun featureMaterialFlags(flags: Int): Int =
        (flags ushr FEATURE_MATERIAL_FLAGS_SHIFT) and FEATURE_MATERIAL_FLAGS_MASK

    internal fun flags(words: IntArray, base: Int): Int = words[base + FLAGS_WORD]
    internal fun tint(words: IntArray, base: Int): Int = words[base + TINT_WORD]
    internal fun emission(words: IntArray, base: Int): Float =
        java.lang.Float.float16ToFloat(words[base + EMISSION_WORD].toShort())

    internal fun packEmission(level: Float, ordinal: Int = 0): Int =
        (java.lang.Float.floatToFloat16(level).toInt() and HALF_WORD_MASK) or (ordinal shl Short.SIZE_BITS)

    internal fun emitterOrdinal(words: IntArray, base: Int): Int = words[base + EMISSION_WORD] ushr Short.SIZE_BITS

    internal fun setEmitterOrdinal(words: IntArray, base: Int, ordinal: Int) {
        val offset = base + EMISSION_WORD
        words[offset] = withEmitterOrdinal(words[offset], ordinal)
    }

    internal fun emissionWord(words: IntArray, base: Int): Int = words[base + EMISSION_WORD]

    /** The emission word [word] with its light ordinal replaced by [ordinal]. */
    internal fun withEmitterOrdinal(word: Int, ordinal: Int): Int {
        require(ordinal in 0..HALF_WORD_MASK)
        return (word and HALF_WORD_MASK) or (ordinal shl Short.SIZE_BITS)
    }

    /** Byte offset of record [record]'s emission word in a record array. */
    internal fun emissionByteOffset(record: Int): Int = (record * UINTS + EMISSION_WORD) * Int.SIZE_BYTES

    internal fun packedUv(words: IntArray, base: Int, corner: Int, sharedSecond: Boolean = false): Int {
        if (!sharedSecond) return words[base + corner]
        return when (corner) {
            0 -> words[base + 2]
            1 -> fourthUv(words, base)
            else -> words[base]
        }
    }

    private fun fourthUv(words: IntArray, base: Int): Int = words[base] xor words[base + 1] xor words[base + 2]

    internal fun canShareFourthUv(words: IntArray, base: Int, uv: Int): Boolean =
        fourthUv(words, base) == uv

    internal fun shareOrWriteQuadSecond(
        words: IntArray, uv: Int, nx: Float, ny: Float, nz: Float, tint: Int, emission: Float,
    ): Boolean {
        val normal = packDirection(nx, ny, nz)
        val packedEmission = packEmission(emission)
        if (canShareFourthUv(words, 0, uv) && words[NORMAL_WORD] == normal &&
            words[TINT_WORD] == tint && words[EMISSION_WORD] == packedEmission
        ) return true
        words[UINTS] = words[2]
        words[UINTS + 1] = uv
        words[UINTS + 2] = words[0]
        words[UINTS + FLAGS_WORD] = words[FLAGS_WORD] or FLAG_QUAD_SECOND_TRI
        words[UINTS + NORMAL_WORD] = normal
        words[UINTS + TANGENT_WORD] = words[TANGENT_WORD]
        words[UINTS + TINT_WORD] = tint
        words[UINTS + EMISSION_WORD] = packedEmission
        return false
    }

    internal fun canShareQuad(words: IntArray, first: Int, second: Int): Boolean =
        words[second] == words[first + 2] && words[second + 1] == fourthUv(words, first) &&
            words[second + 2] == words[first] &&
            (flags(words, first) xor flags(words, second)) == FLAG_QUAD_SECOND_TRI &&
            (NORMAL_WORD until UINTS).all { words[first + it] == words[second + it] }

    internal fun u(uv: Int): Float = (uv and HALF_WORD_MASK).toFloat() / UV_SCALE
    internal fun v(uv: Int): Float = (uv ushr Short.SIZE_BITS).toFloat() / UV_SCALE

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
        rainReach: Int = 0,
        tintA: Float = 1f,
    ) {
        var flags = (layer and LAYER_MASK) or (faceFlags and FACE_FLAGS_MASK) or
            (rainReach shl Short.SIZE_BITS)
        if (handedness < 0f) flags = flags or FLAG_LEFT_HANDED
        if (thin) flags = flags or FLAG_THIN
        writePackedTint(
            out, base, flags, u0, v0, u1, v1, u2, v2, nx, ny, nz,
            packUnorm4x8(tintR, tintG, tintB, tintA), emissionLevel,
        )
    }

    internal fun writePackedTint(
        out: IntArray, base: Int, flags: Int,
        u0: Float, v0: Float, u1: Float, v1: Float, u2: Float, v2: Float,
        nx: Float, ny: Float, nz: Float, tint: Int, emissionLevel: Float,
    ) {
        out[base] = packUv(u0, v0)
        out[base + 1] = packUv(u1, v1)
        out[base + 2] = packUv(u2, v2)
        out[base + FLAGS_WORD] = flags
        out[base + NORMAL_WORD] = packDirection(nx, ny, nz)
        out[base + TANGENT_WORD] = 0
        out[base + TINT_WORD] = tint
        out[base + EMISSION_WORD] = packEmission(emissionLevel)
    }

    fun writeTangent(out: IntArray, base: Int, positionsAndUvs: FloatArray, p: Int) {
        writeTangent(out, base, positionsAndUvs, p, p + 3, p + 6, positionsAndUvs, p + 9, p + 11, p + 13)
    }

    internal fun writeTangent(
        out: IntArray, base: Int,
        positions: FloatArray, a: Int, b: Int, c: Int,
        uvs: FloatArray, uvA: Int, uvB: Int, uvC: Int,
    ) {
        val du1 = uvs[uvB] - uvs[uvA]
        val dv1 = uvs[uvB + 1] - uvs[uvA + 1]
        val du2 = uvs[uvC] - uvs[uvA]
        val dv2 = uvs[uvC + 1] - uvs[uvA + 1]
        val determinant = du1 * dv2 - dv1 * du2
        if (determinant == 0f || !determinant.isFinite()) return
        val sign = if (determinant < 0f) -1f else 1f
        val tx = ((positions[b] - positions[a]) * dv2 - (positions[c] - positions[a]) * dv1) * sign
        val ty = ((positions[b + 1] - positions[a + 1]) * dv2 - (positions[c + 1] - positions[a + 1]) * dv1) * sign
        val tz = ((positions[b + 2] - positions[a + 2]) * dv2 - (positions[c + 2] - positions[a + 2]) * dv1) * sign
        val length = abs(tx) + abs(ty) + abs(tz)
        if (length <= 0f || !length.isFinite()) return
        out[base + FLAGS_WORD] = out[base + FLAGS_WORD] or FLAG_TANGENT or (if (sign < 0f) FLAG_LEFT_HANDED else 0)
        out[base + TANGENT_WORD] = packDirection(tx, ty, tz, length)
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
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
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

    internal fun packUv(u: Float, v: Float): Int {
        require(u in 0f..MAX_UV && v in 0f..MAX_UV) {
            "Terrain UV ($u, $v) is outside unsigned Q1.15 range"
        }
        return (u * UV_SCALE).roundToInt() or ((v * UV_SCALE).roundToInt() shl Short.SIZE_BITS)
    }

    private fun packDirection(x: Float, y: Float, z: Float, length: Float = abs(x) + abs(y) + abs(z)): Int {
        val px = x / length
        val py = y / length
        if (z >= 0f) return packSnorm2x16(px, py)
        return packSnorm2x16(
            (1f - abs(py)) * (if (px < 0f) -1f else 1f),
            (1f - abs(px)) * (if (py < 0f) -1f else 1f),
        )
    }

    private fun packSnorm2x16(x: Float, y: Float): Int {
        val lo = (x * Short.MAX_VALUE).roundToInt() and HALF_WORD_MASK
        val hi = (y * Short.MAX_VALUE).roundToInt() and HALF_WORD_MASK
        return lo or (hi shl Short.SIZE_BITS)
    }

    fun packUnorm4x8(x: Float, y: Float, z: Float, w: Float): Int =
        unorm8(x) or (unorm8(y) shl 8) or (unorm8(z) shl 16) or (unorm8(w) shl 24)

    private fun unorm8(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).roundToInt()
}

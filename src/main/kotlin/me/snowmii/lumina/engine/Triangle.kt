package me.snowmii.lumina.engine

import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.math.floor
import kotlin.math.sqrt

/** Block texture atlas sampled at hit time for appearance and per-texel alpha. */
enum class LuminaAtlas {
    BLOCKS,
    ITEMS,
    PARTICLES,
    CHESTS,
    PAINTINGS,
    MAP_DECORATIONS,
    SHULKER_BOXES,
    DECORATED_POT
}

private const val SECTION_CELL_SIZE = 16
const val CORNER_FLOATS = 8
const val GPU_FLOATS = CORNER_FLOATS * 3

/**
 * One mesh triangle — section-local geometry and shading attrs.
 * Source of truth for HW scene capture; packed to floats only for SW atlas / NEE upload.
 */

data class Vertex(val p: Vector3f, val uv: Vector2f)

data class Triangle(
    /** Section-local cell index 0..4095 (x + y*16 + z*256). */
    val cellIndex: Int,
    val v0: Vertex,
    val v1: Vertex,
    val v2: Vertex,
    /** Solid-render layer (SOLID). Opacity flag only — never derived from lightLevel. */
    val opaque: Boolean,
    /** Block light emission 0..15. Emission flag only — never affects opacity / BLAS bucket. */
    val lightLevel: Float,
    val atlas: LuminaAtlas = LuminaAtlas.BLOCKS,
) {
    companion object {
        fun emissiveCellIndex(
            vertices: FloatArray,
            opaqueLayer: Boolean,
            translucentLayer: Boolean,
            solidCells: ByteArray,
            occupiedCells: ByteArray,
            emissionLevels: FloatArray,
        ): Int {
            val primary = cellIndexFromQuad(vertices)
            if (emissionLevels[primary] > 0f || translucentLayer) return primary
            val opposite = cellIndexFromQuad(vertices, 0.01f)
            val cutoutOnSolidSupport = !opaqueLayer &&
                    solidCells[primary].toInt() != 0 && solidCells[opposite].toInt() == 0
            return if (
                emissionLevels[opposite] > 0f &&
                (occupiedCells[primary].toInt() == 0 || cutoutOnSolidSupport)
            ) opposite else primary
        }

        fun cellIndexFromQuad(vertices: FloatArray, normalOffset: Float = -0.01f): Int {
            val edge1X = vertices[3] - vertices[0]
            val edge1Y = vertices[4] - vertices[1]
            val edge1Z = vertices[5] - vertices[2]
            val edge2X = vertices[6] - vertices[0]
            val edge2Y = vertices[7] - vertices[1]
            val edge2Z = vertices[8] - vertices[2]
            val normalX = edge1Y * edge2Z - edge1Z * edge2Y
            val normalY = edge1Z * edge2X - edge1X * edge2Z
            val normalZ = edge1X * edge2Y - edge1Y * edge2X
            val normalLength = sqrt(normalX * normalX + normalY * normalY + normalZ * normalZ)
            val offset = if (normalLength > 0.000001f) normalOffset / normalLength else 0.0f
            val x = floor((vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f + normalX * offset)
                .toInt().coerceIn(0, SECTION_CELL_SIZE - 1)
            val y = floor((vertices[1] + vertices[4] + vertices[7] + vertices[10]) * 0.25f + normalY * offset)
                .toInt().coerceIn(0, SECTION_CELL_SIZE - 1)
            val z = floor((vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f + normalZ * offset)
                .toInt().coerceIn(0, SECTION_CELL_SIZE - 1)
            return x + y * SECTION_CELL_SIZE + z * SECTION_CELL_SIZE * SECTION_CELL_SIZE
        }
    }
}

/**
 * Compact CPU storage for HW section geometry — avoids per-triangle object graphs
 * (Triangle/Vertex/Vector3f) that were blowing host RAM across render distance.
 *
 * Layout per tri in [posUvLight]: 9×pos + 6×uv + normalized light + RGB tint + source area (20 floats).
 * [meta]: cellIndex in low 12 bits, opaque flag in bit 12.
 */
class PackedTriangles(
    val count: Int,
    val posUvLight: FloatArray,
    val meta: IntArray,
) {
    fun isEmpty(): Boolean = count == 0
    fun isNotEmpty(): Boolean = count != 0

    companion object {
        const val FLOATS_PER_TRI = 20
        const val META_OPAQUE = 1 shl 12
        const val META_TRANSLUCENT = 1 shl 13
        val EMPTY = PackedTriangles(0, FloatArray(0), IntArray(0))

        fun opaque(meta: Int): Boolean = meta and META_OPAQUE != 0
        fun translucent(meta: Int): Boolean = meta and META_TRANSLUCENT != 0
        fun cellIndex(meta: Int): Int = meta and 0xFFF
    }
}

/** Negative values select per-texel PBR emission; positive values are uniform vanilla emission. */
internal fun normalizedLightLevel(pbrLevel: Float, vanillaLevel: Float): Float =
    if (pbrLevel > 0f) -pbrLevel.coerceIn(0f, 1f) else (vanillaLevel / 15f).coerceIn(0f, 1f)

internal fun triangleArea(data: FloatArray, base: Int): Float {
    val abx = data[base + 3] - data[base]
    val aby = data[base + 4] - data[base + 1]
    val abz = data[base + 5] - data[base + 2]
    val acx = data[base + 6] - data[base]
    val acy = data[base + 7] - data[base + 1]
    val acz = data[base + 8] - data[base + 2]
    val cx = aby * acz - abz * acy
    val cy = abz * acx - abx * acz
    val cz = abx * acy - aby * acx
    return 0.5f * sqrt(cx * cx + cy * cy + cz * cz)
}

/** Single-pass mesh capture without ArrayList → array copies. */
class PackedTrianglesBuilder(initialTris: Int = 512) {
    private var posCap = initialTris * PackedTriangles.FLOATS_PER_TRI
    private var metaCap = initialTris
    private var posUvLight = FloatArray(posCap)
    private var meta = IntArray(metaCap)
    private val trianglePositions = HashSet<TrianglePositionKey>(initialTris)
    var count = 0
        private set

    private var emissivePosCap = 128 * PackedTriangles.FLOATS_PER_TRI
    private var emissiveMetaCap = 128
    private var emissivePosUvLight = FloatArray(emissivePosCap)
    private var emissiveMeta = IntArray(emissiveMetaCap)
    var emissiveCount = 0
        private set

    fun reset() {
        count = 0
        emissiveCount = 0
        trianglePositions.clear()
    }

    fun appendTri(
        vertices: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
        a: Int,
        b: Int,
        c: Int,
        opaque: Boolean,
        translucent: Boolean,
        lightLevel: Float,
        cellIndex: Int,
    ) {
        if (!trianglePositions.add(TrianglePositionKey.of(vertices, a, b, c))) return
        ensure(count + 1)
        val base = count * PackedTriangles.FLOATS_PER_TRI
        posUvLight[base] = vertices[a * 3]
        posUvLight[base + 1] = vertices[a * 3 + 1]
        posUvLight[base + 2] = vertices[a * 3 + 2]
        posUvLight[base + 3] = vertices[b * 3]
        posUvLight[base + 4] = vertices[b * 3 + 1]
        posUvLight[base + 5] = vertices[b * 3 + 2]
        posUvLight[base + 6] = vertices[c * 3]
        posUvLight[base + 7] = vertices[c * 3 + 1]
        posUvLight[base + 8] = vertices[c * 3 + 2]
        posUvLight[base + 9] = uvs[a * 2]
        posUvLight[base + 10] = uvs[a * 2 + 1]
        posUvLight[base + 11] = uvs[b * 2]
        posUvLight[base + 12] = uvs[b * 2 + 1]
        posUvLight[base + 13] = uvs[c * 2]
        posUvLight[base + 14] = uvs[c * 2 + 1]
        posUvLight[base + 15] = lightLevel
        // ponytail: triangle-average tint; add per-vertex tint only if one-quad biome gradients matter.
        for (channel in 0 until 3) {
            posUvLight[base + 16 + channel] =
                (colors[a * 3 + channel] + colors[b * 3 + channel] + colors[c * 3 + channel]) / 3f
        }
        posUvLight[base + 19] = 0f
        meta[count] = cellIndex or
                (if (opaque) PackedTriangles.META_OPAQUE else 0) or
                (if (translucent) PackedTriangles.META_TRANSLUCENT else 0)
        if (lightLevel != 0f) {
            ensureEmissive(emissiveCount + 1)
            val eBase = emissiveCount * PackedTriangles.FLOATS_PER_TRI
            System.arraycopy(posUvLight, base, emissivePosUvLight, eBase, PackedTriangles.FLOATS_PER_TRI)
            emissiveMeta[emissiveCount] = meta[count]
            emissiveCount++
        }
        count++
    }

    fun buildHw(): PackedTriangles {
        if (count == 0) return PackedTriangles.EMPTY
        return PackedTriangles(
            count,
            posUvLight.copyOf(count * PackedTriangles.FLOATS_PER_TRI),
            meta.copyOf(count),
        )
    }

    fun buildEmissive(): PackedTriangles {
        if (emissiveCount == 0) return PackedTriangles.EMPTY
        val data = emissivePosUvLight.copyOf(emissiveCount * PackedTriangles.FLOATS_PER_TRI)
        val areaByCell = FloatArray(SECTION_CELL_SIZE * SECTION_CELL_SIZE * SECTION_CELL_SIZE)
        for (triangle in 0 until emissiveCount) {
            val base = triangle * PackedTriangles.FLOATS_PER_TRI
            areaByCell[PackedTriangles.cellIndex(emissiveMeta[triangle])] += triangleArea(data, base)
        }
        for (triangle in 0 until emissiveCount) {
            val base = triangle * PackedTriangles.FLOATS_PER_TRI
            data[base + 19] = areaByCell[PackedTriangles.cellIndex(emissiveMeta[triangle])]
        }
        return PackedTriangles(emissiveCount, data, emissiveMeta.copyOf(emissiveCount))
    }

    private fun ensure(needed: Int) {
        if (needed <= metaCap) return
        val cap = maxOf(needed * 2, metaCap * 2, 64)
        posUvLight = posUvLight.copyOf(cap * PackedTriangles.FLOATS_PER_TRI)
        meta = meta.copyOf(cap)
        metaCap = cap
    }

    private fun ensureEmissive(needed: Int) {
        if (needed <= emissiveMetaCap) return
        val cap = maxOf(needed * 2, emissiveMetaCap * 2, 32)
        emissivePosUvLight = emissivePosUvLight.copyOf(cap * PackedTriangles.FLOATS_PER_TRI)
        emissiveMeta = emissiveMeta.copyOf(cap)
        emissiveMetaCap = cap
    }

    private class TrianglePositionKey private constructor(private val bits: IntArray) {
        override fun equals(other: Any?): Boolean =
            other is TrianglePositionKey && bits.contentEquals(other.bits)

        override fun hashCode(): Int = bits.contentHashCode()

        companion object {
            fun of(vertices: FloatArray, a: Int, b: Int, c: Int): TrianglePositionKey {
                val corners = arrayOf(a, b, c).sortedWith { left, right ->
                    compareCorner(vertices, left, right)
                }
                return TrianglePositionKey(IntArray(9) { index ->
                    val value = vertices[corners[index / 3] * 3 + index % 3]
                    if (value == 0f) 0 else value.toBits()
                })
            }

            private fun compareCorner(vertices: FloatArray, left: Int, right: Int): Int {
                for (axis in 0..2) {
                    val comparison = vertices[left * 3 + axis].compareTo(vertices[right * 3 + axis])
                    if (comparison != 0) return comparison
                }
                return 0
            }
        }
    }
}


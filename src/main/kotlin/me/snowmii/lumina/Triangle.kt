package me.snowmii.lumina

import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.math.floor
import kotlin.math.sqrt

/** Block texture atlas sampled at hit time for appearance and per-texel alpha. */
enum class LuminaAtlas {
    BLOCK,
}

data class Position(
    val p0: Vector3f,
    val p1: Vector3f,
    val p2: Vector3f,
) {
    constructor(vertices: FloatArray, a: Int, b: Int, c: Int) : this(
        cornerPos(vertices, a),
        cornerPos(vertices, b),
        cornerPos(vertices, c),
    )
}

data class UV(
    val uv0: Vector2f,
    val uv1: Vector2f,
    val uv2: Vector2f,
) {
    constructor(uvs: FloatArray, a: Int, b: Int, c: Int) : this(
        cornerUv(uvs, a),
        cornerUv(uvs, b),
        cornerUv(uvs, c),
    )
}

private const val SECTION_CELL_SIZE = 16

/**
 * One mesh triangle — section-local geometry and shading attrs.
 * Source of truth for HW scene capture; packed to floats only for SW atlas / NEE upload.
 */
data class Triangle(
    /** Section-local cell index 0..4095 (x + y*16 + z*256). */
    val cellIndex: Int,
    /** Solid-render layer (SOLID) — BLAS opaque bucket when [lightLevel] is zero. */
    val opaque: Boolean,
    /** Block light emission 0..15; non-zero forces non-opaque BLAS path. */
    val lightLevel: Float,
    val position: Position,
    val uv: UV,
    val atlas: LuminaAtlas = LuminaAtlas.BLOCK,
) {
    constructor(
        cellIndex: Int,
        opaque: Boolean,
        lightLevel: Float,
        p0: Vector3f,
        p1: Vector3f,
        p2: Vector3f,
        uv0: Vector2f,
        uv1: Vector2f,
        uv2: Vector2f,
        atlas: LuminaAtlas = LuminaAtlas.BLOCK,
    ) : this(cellIndex, opaque, lightLevel, Position(p0, p1, p2), UV(uv0, uv1, uv2), atlas)

    constructor(
        vertices: FloatArray,
        uvs: FloatArray,
        opaque: Boolean,
        lightLevel: Float,
        a: Int,
        b: Int,
        c: Int,
        atlas: LuminaAtlas = LuminaAtlas.BLOCK,
    ) : this(
        cellIndexFromQuad(vertices),
        opaque,
        lightLevel,
        Position(vertices, a, b, c),
        UV(uvs, a, b, c),
        atlas,
    )

    /** Legacy GPU layout: 8 floats per corner (24/tri) for SW atlas and emissive NEE texture. */
    fun toGpuFloats(): FloatArray {
        val out = FloatArray(GPU_FLOATS)
        writeCorner(out, 0, position.p0, uv.uv0, opaque, lightLevel, atlas)
        writeCorner(out, CORNER_FLOATS, position.p1, uv.uv1, false, 0f, atlas)
        writeCorner(out, CORNER_FLOATS * 2, position.p2, uv.uv2, false, 0f, atlas)
        return out
    }

    fun writeWorldGpuFloats(dest: FloatArray, destOffset: Int, worldX: Int, worldY: Int, worldZ: Int) {
        writeCorner(dest, destOffset, position.p0, uv.uv0, opaque, lightLevel, atlas, worldX, worldY, worldZ)
        writeCorner(dest, destOffset + CORNER_FLOATS, position.p1, uv.uv1, false, 0f, atlas, worldX, worldY, worldZ)
        writeCorner(
            dest, destOffset + CORNER_FLOATS * 2, position.p2, uv.uv2, false, 0f, atlas,
            worldX, worldY, worldZ,
        )
    }

    companion object {
        const val CORNER_FLOATS = 8
        const val GPU_FLOATS = CORNER_FLOATS * 3

        fun emissiveCellIndex(
            vertices: FloatArray,
            opaqueLayer: Boolean,
            solidCells: ByteArray,
            occupiedCells: ByteArray,
            emissionLevels: FloatArray,
        ): Int {
            val primary = cellIndexFromQuad(vertices)
            if (emissionLevels[primary] > 0f) return primary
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

        private fun writeCorner(
            out: FloatArray,
            offset: Int,
            corner: Vector3f,
            uv: Vector2f,
            opaque: Boolean,
            lightLevel: Float,
            atlas: LuminaAtlas,
            worldX: Int = 0,
            worldY: Int = 0,
            worldZ: Int = 0,
        ) {
            out[offset] = corner.x + worldX
            out[offset + 1] = corner.y + worldY
            out[offset + 2] = corner.z + worldZ
            out[offset + 3] = uv.x
            out[offset + 4] = uv.y
            out[offset + 5] = if (opaque) 1f else 0f
            out[offset + 6] = atlas.ordinal.toFloat()
            out[offset + 7] = lightLevel
        }
    }
}

private fun cornerPos(vertices: FloatArray, index: Int): Vector3f =
    Vector3f(vertices[index * 3], vertices[index * 3 + 1], vertices[index * 3 + 2])

private fun cornerUv(uvs: FloatArray, index: Int): Vector2f =
    Vector2f(uvs[index * 2], uvs[index * 2 + 1])

fun List<Triangle>.toGpuFloatArray(): FloatArray =
    FloatArray(size * Triangle.GPU_FLOATS).also { out ->
        forEachIndexed { index, triangle ->
            triangle.toGpuFloats().copyInto(out, index * Triangle.GPU_FLOATS)
        }
    }

/**
 * Compact CPU storage for HW section geometry — avoids per-triangle object graphs
 * (Triangle/Position/UV/Vector3f) that were blowing host RAM across render distance.
 *
 * Layout per tri in [posUvLight]: 9×pos + 6×uv + light (16 floats).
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
        const val FLOATS_PER_TRI = 16
        const val META_OPAQUE = 1 shl 12
        val EMPTY = PackedTriangles(0, FloatArray(0), IntArray(0))

        fun opaque(meta: Int): Boolean = meta and META_OPAQUE != 0
        fun cellIndex(meta: Int): Int = meta and 0xFFF
    }
}

/** Single-pass mesh capture without ArrayList → array copies. */
class PackedTrianglesBuilder(initialTris: Int = 512) {
    private var posCap = initialTris * PackedTriangles.FLOATS_PER_TRI
    private var metaCap = initialTris
    private var posUvLight = FloatArray(posCap)
    private var meta = IntArray(metaCap)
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
    }

    fun appendTri(
        vertices: FloatArray,
        uvs: FloatArray,
        a: Int,
        b: Int,
        c: Int,
        opaque: Boolean,
        lightLevel: Float,
        cellIndex: Int,
    ) {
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
        meta[count] = cellIndex or (if (opaque) PackedTriangles.META_OPAQUE else 0)
        if (lightLevel > 0f) {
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
        return PackedTriangles(
            emissiveCount,
            emissivePosUvLight.copyOf(emissiveCount * PackedTriangles.FLOATS_PER_TRI),
            emissiveMeta.copyOf(emissiveCount),
        )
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
}


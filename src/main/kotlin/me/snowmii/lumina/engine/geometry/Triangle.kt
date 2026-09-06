package me.snowmii.lumina.engine.geometry

import kotlin.math.floor
import kotlin.math.sqrt

private const val SECTION_CELL_SIZE = 16

/**
 * Geometric cell index computation for section quad emissions.
 */
object EmissiveCellResolver {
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

/** Backward-compatibility alias for [EmissiveCellResolver]. */
typealias Triangle = EmissiveCellResolver

/** Negative values select per-texel PBR emission; positive values are uniform vanilla emission. */
fun normalizedLightLevel(pbrLevel: Float, vanillaLevel: Float): Float =
    if (pbrLevel > 0f) -pbrLevel.coerceIn(0f, 1f) else (vanillaLevel / 15f).coerceIn(0f, 1f)

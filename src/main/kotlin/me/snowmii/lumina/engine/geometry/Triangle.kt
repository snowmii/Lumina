package me.snowmii.lumina.engine.geometry

import kotlin.math.floor
import kotlin.math.sqrt

private const val SECTION_CELL_SIZE = 16

object EmissiveCellResolver {
    fun cellIndexFromQuad(vertices: FloatArray, normalOffset: Float = -0.01f): Int {
        val x = blockBehindQuad(vertices, 0, normalOffset).coerceIn(0, SECTION_CELL_SIZE - 1)
        val y = blockBehindQuad(vertices, 1, normalOffset).coerceIn(0, SECTION_CELL_SIZE - 1)
        val z = blockBehindQuad(vertices, 2, normalOffset).coerceIn(0, SECTION_CELL_SIZE - 1)
        return x + y * SECTION_CELL_SIZE + z * SECTION_CELL_SIZE * SECTION_CELL_SIZE
    }

    fun blockBehindQuad(vertices: FloatArray, axis: Int, normalOffset: Float = -0.01f): Int {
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
        val normal = when (axis) {
            0 -> normalX
            1 -> normalY
            else -> normalZ
        }
        val centroid = (vertices[axis] + vertices[3 + axis] + vertices[6 + axis] + vertices[9 + axis]) * 0.25f
        return floor(centroid + normal * offset).toInt()
    }
}

private const val FULL_BLOCK_AREA = 6f
private const val REFERENCE_COVERAGE = 0.277f
private const val MAX_CELL_BOOST = 64f

class EmitterCells {
    private val level = FloatArray(4096)
    private val lightLevel = FloatArray(4096)
    private val emissiveArea = FloatArray(4096)
    private val partial = BooleanArray(4096)
    private val touched = IntArray(4096)
    private var touchedCount = 0

    fun add(cell: Int, vanillaLevel: Float, quadArea: Float, coverage: Float, onBoundary: Boolean) {
        if (level[cell] == 0f) touched[touchedCount++] = cell
        level[cell] = maxOf(level[cell], if (vanillaLevel > 0f) vanillaLevel else 1f)
        lightLevel[cell] = maxOf(lightLevel[cell], vanillaLevel)
        emissiveArea[cell] += quadArea * coverage
        partial[cell] = partial[cell] || !onBoundary
    }

    fun emission(cell: Int): Float {
        val emitting = emissiveArea[cell]
        val boost = if (!partial[cell] || !(emitting > 0f) || lightLevel[cell] == 0f) 1f
            else (FULL_BLOCK_AREA * REFERENCE_COVERAGE / emitting).coerceIn(1f, MAX_CELL_BOOST)
        return -level[cell] * boost
    }

    fun clear() {
        for (i in 0..<touchedCount) {
            val cell = touched[i]
            level[cell] = 0f; lightLevel[cell] = 0f; emissiveArea[cell] = 0f
            partial[cell] = false
        }
        touchedCount = 0
    }
}

internal fun quadArea(v: FloatArray): Float {
    val ax = v[6] - v[0]; val ay = v[7] - v[1]; val az = v[8] - v[2]
    val bx = v[9] - v[3]; val by = v[10] - v[4]; val bz = v[11] - v[5]
    val nx = ay * bz - az * by; val ny = az * bx - ax * bz; val nz = ax * by - ay * bx
    return 0.5f * sqrt(nx * nx + ny * ny + nz * nz)
}

internal fun quadOnCellBoundary(v: FloatArray): Boolean = (0..2).any { axis ->
    val a = v[axis]
    v[3 + axis] == a && v[6 + axis] == a && v[9 + axis] == a && kotlin.math.abs(a - kotlin.math.round(a)) < 1.0e-3f
}

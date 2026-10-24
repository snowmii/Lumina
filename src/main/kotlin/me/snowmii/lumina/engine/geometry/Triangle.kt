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

/** A full cube's surface in blocks^2: the flux reference for partial-model emitters. */
private const val FULL_BLOCK_AREA = 6f
/** Emissive-texel coverage of vanilla glowstone under the vanilla rule (see vanillaEmissionWeight). */
private const val REFERENCE_COVERAGE = 0.277f
private const val MAX_CELL_BOOST = 64f
/** Below this emissive fraction a vanilla cell has no recognisable glow texels (lava, magma, crying obsidian). */
private const val UNIFORM_FALLBACK_COVERAGE = 0.02f

/**
 * Per-cell emission resolve for a section capture. Triangle levels: negative = per texel (|level| times the
 * atlas emission weight), positive = uniform. Only emissive texels glow; light level sets a partial model's
 * flux: a torch, lantern or campfire (any emissive face inside the cell) is scaled so its emissive-texel area
 * equals level x a fully exposed glowstone's, whether the texels come from LabPBR or the vanilla rule.
 * Full cubes stay x1 so a culled cube's visible faces are never boosted.
 */
class EmitterCells {
    private val level = FloatArray(4096)
    private val lightLevel = FloatArray(4096)
    private val emissiveArea = FloatArray(4096)
    private val area = FloatArray(4096)
    private val partial = BooleanArray(4096)
    private val mapped = BooleanArray(4096)
    private val touched = IntArray(4096)
    private var touchedCount = 0

    /** [vanillaLevel] is the block's 0..1 light level; [coverage] the quad's mean alpha x emission weight. */
    fun add(cell: Int, vanillaLevel: Float, pbrMapped: Boolean, quadArea: Float, coverage: Float, onBoundary: Boolean) {
        if (area[cell] == 0f && level[cell] == 0f) touched[touchedCount++] = cell
        level[cell] = maxOf(level[cell], if (vanillaLevel > 0f) vanillaLevel else 1f)
        lightLevel[cell] = maxOf(lightLevel[cell], vanillaLevel)
        emissiveArea[cell] += quadArea * coverage
        area[cell] += quadArea
        partial[cell] = partial[cell] || !onBoundary
        mapped[cell] = mapped[cell] || pbrMapped
    }

    fun emission(cell: Int): Float {
        val uniform = !mapped[cell] && emissiveArea[cell] < UNIFORM_FALLBACK_COVERAGE * area[cell]
        val emitting = if (uniform) area[cell] else emissiveArea[cell]
        // Flux = level x boost x emitting = light level x a glowstone's emissive area.
        val boost = if (!partial[cell] || !(emitting > 0f) || lightLevel[cell] == 0f) 1f
            else (FULL_BLOCK_AREA * REFERENCE_COVERAGE / emitting).coerceIn(1f, MAX_CELL_BOOST)
        return level[cell] * boost * if (uniform) 1f else -1f
    }

    fun clear() {
        for (i in 0..<touchedCount) {
            val cell = touched[i]
            level[cell] = 0f; lightLevel[cell] = 0f; emissiveArea[cell] = 0f; area[cell] = 0f
            partial[cell] = false; mapped[cell] = false
        }
        touchedCount = 0
    }
}

/** Quad area and whether it lies on a cell face (a full-cube face, culled neighbours or not). */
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

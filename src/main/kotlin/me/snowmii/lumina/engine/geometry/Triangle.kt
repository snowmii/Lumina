package me.snowmii.lumina.engine.geometry

import kotlin.math.floor
import kotlin.math.sqrt

private const val SECTION_CELL_SIZE = 16

/** Block cells just behind (`b*`) and just in front of (`f*`) a quad, from one normal evaluation. */
internal class QuadCells {
    var bx = 0; var by = 0; var bz = 0
    var fx = 0; var fy = 0; var fz = 0

    val flat: Boolean get() = bx == fx && by == fy && bz == fz

    val emitterCell: Int get() {
        val last = SECTION_CELL_SIZE - 1
        return bx.coerceIn(0, last) + by.coerceIn(0, last) * SECTION_CELL_SIZE +
            bz.coerceIn(0, last) * SECTION_CELL_SIZE * SECTION_CELL_SIZE
    }

    fun of(v: FloatArray): QuadCells {
        val e1x = v[3] - v[0]; val e1y = v[4] - v[1]; val e1z = v[5] - v[2]
        val e2x = v[6] - v[0]; val e2y = v[7] - v[1]; val e2z = v[8] - v[2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val length = sqrt(nx * nx + ny * ny + nz * nz)
        val back = if (length > 0.000001f) -CELL_PROBE / length else 0f
        val front = if (length > 0.000001f) CELL_PROBE / length else 0f
        val cx = (v[0] + v[3] + v[6] + v[9]) * 0.25f
        val cy = (v[1] + v[4] + v[7] + v[10]) * 0.25f
        val cz = (v[2] + v[5] + v[8] + v[11]) * 0.25f
        bx = floor(cx + nx * back).toInt(); by = floor(cy + ny * back).toInt(); bz = floor(cz + nz * back).toInt()
        fx = floor(cx + nx * front).toInt(); fy = floor(cy + ny * front).toInt(); fz = floor(cz + nz * front).toInt()
        return this
    }

    private companion object {
        // Smaller than Minecraft's thinnest inset face (template_fire_side at 0.01/16 = 0.000625;
        // glow_lichen/sculk_vein at 0.1/16 = 0.00625) so inset quads stay inside their own cell.
        const val CELL_PROBE = 0.0005f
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

    internal val retainedBytes: Long get() = (level.size + lightLevel.size + emissiveArea.size) * Float.SIZE_BYTES.toLong() +
        partial.size + touched.size * Int.SIZE_BYTES.toLong()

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
        return level[cell] * boost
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

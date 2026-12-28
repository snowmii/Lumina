package me.snowmii.lumina.water

import me.snowmii.lumina.materials.water.WaveSpectrum
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WaveSpectrumTest {
    @Test
    fun surfaceSlopesAreIsotropicAndMatchCoxMunk() {
        val modes = WaveSpectrum.modes()
        val grid = WaveSpectrum.GRID
        val floats = WaveSpectrum.MODE_BYTES / Float.SIZE_BYTES
        fun coefficient(cascade: Int, row: Int, column: Int): Pair<Double, Double> {
            val base = ((cascade * grid + row) * grid + column) * floats
            val values = DoubleArray(4) { modes.getFloat((base + it) * Float.SIZE_BYTES).toDouble() }
            return (values[0] + values[2]) to (values[1] + values[3])
        }
        var varX = 0.0
        var varZ = 0.0
        for (cascade in 0..<WaveSpectrum.cascades) for (row in 0..<grid) for (column in 0..<grid) {
            val (re, im) = coefficient(cascade, row, column)
            val (mirrorRe, mirrorIm) = coefficient(cascade, (grid - row) % grid, (grid - column) % grid)
            varX += ((re + mirrorRe) / 2).let { it * it } + ((im - mirrorIm) / 2).let { it * it }
            varZ += ((im + mirrorIm) / 2).let { it * it } + ((re - mirrorRe) / 2).let { it * it }
        }
        assertTrue(abs(varX / WaveSpectrum.axisSlopeVariance - 1) < 0.1, "x slope variance $varX")
        assertTrue(abs(varZ / WaveSpectrum.axisSlopeVariance - 1) < 0.1, "z slope variance $varZ")
        assertTrue(abs(varX / varZ - 1) < 0.1, "isotropy ratio ${varX / varZ}")
    }

    @Test
    fun spectrumHasNoStandingWavesAndNoNetDrift() {
        val grid = WaveSpectrum.GRID
        fun signed(index: Int) = if (index < grid / 2) index else index - grid
        var netX = 0.0
        var netZ = 0.0
        var totalSlope = 0.0
        for (cascade in 0..<WaveSpectrum.cascades) {
            val tile = 2.0.pow(WaveSpectrum.tileLog2) / WaveSpectrum.CASCADE_RATIO.toDouble().pow(cascade)
            val step = 2.0 * PI / tile
            val low = if (cascade == 0) 0.0 else (grid / 4.0) * 2.0 * PI / (tile * WaveSpectrum.CASCADE_RATIO)
            val top = (grid / 4.0) * 2.0 * PI / tile
            for (row in 0..<grid) for (column in 0..<grid) {
                val kx = signed(column) * step
                val kz = signed(row) * step
                val k = hypot(kx, kz)
                if (k == 0.0 || k < low || k >= top) continue
                val dPos = WaveSpectrum.density(kx, kz)
                val dNeg = WaveSpectrum.density(-kx, -kz)
                assertEquals(0.0, dPos * dNeg, "antipodal pair ($kx, $kz) overlaps and forms standing waves")
                val slopeEnergy = k * k * dPos * step * step
                netX += slopeEnergy * (kx / k)
                netZ += slopeEnergy * (kz / k)
                totalSlope += slopeEnergy
            }
        }
        val drift = hypot(netX, netZ) / totalSlope
        assertTrue(drift < 0.02, "net directional drift $drift")
    }
}

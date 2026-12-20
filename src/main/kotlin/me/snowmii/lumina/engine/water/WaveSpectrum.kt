package me.snowmii.lumina.engine.water

import net.minecraft.SharedConstants
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Isotropic traveling ripples for calm light air, as Fourier modes the GPU sums into slope textures each frame.
 *
 * Pierson–Moskowitz gravity–capillary spectrum with viscous high-wavenumber damping, scaled to Cox & Munk's
 * sheltered/calm mean-square slope. A three-fold odd-harmonic logarithmic spiral angular mask excites only one
 * mode of every antipodal pair (+k, -k) so waves travel instead of oscillating in place, while keeping exact
 * three-fold rotational symmetry (zero net drift and equal x/z slope variance) at every wavenumber.
 */
internal object WaveSpectrum {
    const val GRID = 256
    const val CASCADE_RATIO = 4
    const val MODE_BYTES = 6 * Int.SIZE_BYTES

    private const val GRAVITY = 9.81
    private const val TENSION_PER_DENSITY = 0.0728 / 1000.0
    private const val LIGHT_AIR_BEAUFORT = 1.25
    private const val SAMPLES_PER_WAVELENGTH = 4
    private const val PM_PEAK_SHAPE = 5.0 / 4.0
    private const val PM_PEAK_FROUDE = 0.877
    private const val BEAUFORT_SPEED_SCALE = 0.836
    private const val BEAUFORT_SPEED_EXPONENT = 1.5
    private const val COX_MUNK_SLICK_CALM = 0.003
    private const val COX_MUNK_SLICK_PER_WIND = 1.4e-3
    private const val ANGULAR_FOLD = 3.0
    private val GOLDEN_RATIO = (1.0 + sqrt(5.0)) / 2.0
    private const val DAY_SECONDS = SharedConstants.TICKS_PER_GAME_DAY.toDouble() / SharedConstants.TICKS_PER_SECOND

    private val windSpeed = BEAUFORT_SPEED_SCALE * LIGHT_AIR_BEAUFORT.pow(BEAUFORT_SPEED_EXPONENT)
    private val peakWavenumber = PM_PEAK_FROUDE * PM_PEAK_FROUDE * GRAVITY / (windSpeed * windSpeed)
    private val totalSlopeVariance = COX_MUNK_SLICK_CALM + COX_MUNK_SLICK_PER_WIND * windSpeed
    val axisSlopeVariance = totalSlopeVariance / 2.0

    const val tileLog2 = 5
    const val cascades = 2

    private fun tile(cascade: Int) = 2.0.pow(tileLog2) / CASCADE_RATIO.toDouble().pow(cascade)
    private fun bandTop(cascade: Int) = GRID / SAMPLES_PER_WAVELENGTH * 2.0 * PI / tile(cascade)
    private val viscousCutoff = bandTop(0) * 2.0

    internal fun density(kx: Double, kz: Double): Double {
        val k = hypot(kx, kz)
        if (k == 0.0 || k >= bandTop(cascades - 1)) return 0.0
        val angle = atan2(kz, kx)
        val spiralPhase = (PI / ANGULAR_FOLD) * GOLDEN_RATIO * (ln(k / peakWavenumber) / ln(2.0))
        val lobe = max(0.0, cos(ANGULAR_FOLD * (angle - spiralPhase)))
        val peakTerm = exp(-PM_PEAK_SHAPE * (peakWavenumber / k).pow(2))
        val viscousTerm = exp(-0.5 * (k / viscousCutoff).pow(2))
        return k.pow(-4) * peakTerm * viscousTerm * lobe * lobe
    }

    private fun signed(index: Int) = if (index < GRID / 2) index else index - GRID

    private fun cyclesPerDay(k: Double) =
        (sqrt(GRAVITY * k + TENSION_PER_DENSITY * k * k * k) * DAY_SECONDS / (2 * PI)).roundToInt()

    fun modes(seed: Long = 0L): ByteBuffer {
        val count = cascades * GRID * GRID
        val variance = DoubleArray(count)
        var unscaledSlopeVariance = 0.0
        for (cascade in 0..<cascades) {
            val step = 2 * PI / tile(cascade)
            val low = if (cascade == 0) 0.0 else bandTop(cascade - 1)
            for (row in 0..<GRID) for (column in 0..<GRID) {
                val kx = signed(column) * step
                val kz = signed(row) * step
                val k = hypot(kx, kz)
                if (k == 0.0 || k < low || k >= bandTop(cascade)) continue
                val v = density(kx, kz) * step * step
                variance[(cascade * GRID + row) * GRID + column] = v
                unscaledSlopeVariance += k * k * v
            }
        }
        val scale = totalSlopeVariance / unscaledSlopeVariance
        val random = Random(seed)
        val h0 = DoubleArray(2 * count)
        for (i in 0..<count) {
            val amplitude = sqrt(scale * variance[i] / 4)
            h0[2 * i] = amplitude * random.nextGaussian()
            h0[2 * i + 1] = amplitude * random.nextGaussian()
        }
        val out = ByteBuffer.allocateDirect(count * MODE_BYTES).order(ByteOrder.nativeOrder())
        for (cascade in 0..<cascades) {
            val step = 2 * PI / tile(cascade)
            for (row in 0..<GRID) for (column in 0..<GRID) {
                val i = (cascade * GRID + row) * GRID + column
                val mirror = (cascade * GRID + (GRID - row) % GRID) * GRID + (GRID - column) % GRID
                val kx = signed(column) * step
                val kz = signed(row) * step
                val re = h0[2 * i]
                val im = h0[2 * i + 1]
                val mirrorRe = h0[2 * mirror]
                val mirrorIm = -h0[2 * mirror + 1]
                out.putFloat((-kz * re - kx * im).toFloat()).putFloat((kx * re - kz * im).toFloat())
                out.putFloat((-kz * mirrorRe - kx * mirrorIm).toFloat()).putFloat((kx * mirrorRe - kz * mirrorIm).toFloat())
                out.putInt(cyclesPerDay(hypot(kx, kz))).putInt(0)
            }
        }
        return out.flip()
    }
}

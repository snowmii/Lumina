package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.SkylightFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Immutable lighting inputs; azimuth is applied during lookup, disks are evaluated separately. */
internal data class SkyLighting(val elevation: Float, val sun: Float, val moon: Float) {
    companion object {
        fun from(frame: SkylightFrame) = SkyLighting(frame.sunDirection.y, frame.sunIntensity, frame.moonIntensity)
    }
}

internal data class SkyCacheRequest(val epoch: Long, val lighting: SkyLighting)
internal data class SkyCacheSnapshot(val request: SkyCacheRequest, val data: ByteBuffer)

/** Coalesces render requests. Only complete, immutable tables cross back to the render thread. */
internal class CpuSkyCache : AutoCloseable {
    private val epoch = AtomicLong()
    private val requested = AtomicReference<SkyCacheRequest?>()
    private val completed = AtomicReference<SkyCacheSnapshot?>()
    private val worker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "lumina-atmosphere").apply { isDaemon = true }
    }

    init {
        // Atmosphere scattering changes slowly; coalesce frames rather than queue a job per frame.
        worker.scheduleWithFixedDelay({
            val request = requested.get()
            if (request != null && request != completed.get()?.request) {
                val data = calculate(request.lighting)
                if (data != null && request.epoch == epoch.get()) {
                    completed.set(SkyCacheSnapshot(request, data))
                }
            }
        }, 0, UPDATE_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)
    }

    fun snapshot(lighting: SkyLighting): SkyCacheSnapshot? {
        val currentEpoch = epoch.get()
        requested.set(SkyCacheRequest(currentEpoch, lighting))
        return completed.get()?.takeIf { it.request.epoch == currentEpoch }
    }

    fun invalidate() {
        epoch.incrementAndGet()
        requested.set(null)
        completed.set(null)
    }

    override fun close() {
        worker.shutdownNow()
        invalidate()
    }

    companion object {
        const val WIDTH = 256
        const val HEIGHT = 129
        const val HEADER_BYTES = 16
        const val BYTE_SIZE = HEADER_BYTES + WIDTH * HEIGHT * 16
        private const val UPDATE_INTERVAL_MILLIS = 50L

        /** Same eight-step atmosphere as atmosphere.glsl, without celestial disks. */
        internal fun calculate(lighting: SkyLighting): ByteBuffer? {
            val buffer = ByteBuffer.allocateDirect(BYTE_SIZE).order(ByteOrder.nativeOrder())
            buffer.putInt(WIDTH).putInt(HEIGHT).putInt(0).putInt(0)
            val atmosphere = SkyAtmosphere(lighting)
            for (y in 0 until HEIGHT) {
                if (Thread.currentThread().isInterrupted) return null
                // Include the horizon and zenith exactly, concentrating rows near the horizon.
                val v = y.toDouble() / (HEIGHT - 1)
                val elevation = v * v * PI / 2.0
                for (x in 0 until WIDTH) {
                    // Scattering is symmetric about the sun's vertical plane.
                    val azimuth = x.toDouble() / (WIDTH - 1) * PI
                    val color = atmosphere.evaluate(
                        cos(azimuth) * cos(elevation), sin(elevation), sin(azimuth) * cos(elevation),
                    )
                    for (value in color) buffer.putFloat(value.toFloat())
                    buffer.putFloat(0f)
                }
            }
            buffer.flip()
            return buffer.asReadOnlyBuffer().order(ByteOrder.nativeOrder())
        }
    }
}

/** Worker-local scratch avoids allocating vectors inside the integration loops. */
private class SkyAtmosphere(private val lighting: SkyLighting) {
    private val sunY = lighting.elevation.toDouble().coerceIn(-1.0, 1.0)
    private val sunX = sqrt(max(0.0, 1.0 - sunY * sunY))
    private val optical = DoubleArray(RGB_CHANNELS)
    private val lightDepth = DoubleArray(RGB_CHANNELS)
    private val color = DoubleArray(RGB_CHANNELS)
    private val position = doubleArrayOf(0.0, 0.0, 0.0)

    fun evaluate(dx: Double, dy: Double, dz: Double): DoubleArray {
        optical.fill(0.0)
        color.fill(0.0)
        val observer = PLANET + OBSERVER_HEIGHT
        val b = observer * dy
        val distance = -b + sqrt(b * b - observer * observer + ATMOSPHERE * ATMOSPHERE)
        val sunCos = dx * sunX + dy * sunY
        for (step in 0 until VIEW_STEPS) {
            val start = step.toDouble() / VIEW_STEPS
            val end = (step + 1).toDouble() / VIEW_STEPS
            val length = distance * (end * end - start * start)
            val t = distance * start * start + length / 2.0
            val px = dx * t
            val py = observer + dy * t
            val pz = dz * t
            val height = sqrt(px * px + py * py + pz * pz) - PLANET
            val rayleigh = exp(-height / RAYLEIGH_HEIGHT) * length
            val mie = exp(-height / MIE_HEIGHT) * length
            val ozone = max(0.0, 1.0 - abs(height - OZONE_PEAK) / OZONE_WIDTH) * length
            position[0] = px
            position[1] = py
            position[2] = pz
            integrateLights(sunCos, rayleigh, mie, ozone)
            for (channel in 0..2) {
                optical[channel] += BETA_R[channel] * rayleigh + MIE_EXTINCTION * mie + BETA_O[channel] * ozone
            }
        }
        return color
    }

    private fun integrateLights(sunCos: Double, rayleigh: Double, mie: Double, ozone: Double) {
        for (light in 0..1) {
            val intensity = if (light == 0) lighting.sun.toDouble() else lighting.moon.toDouble()
            if (intensity <= LIGHT_EPSILON) continue
            val sign = if (light == 0) 1.0 else -1.0
            opticalDepth(position[0], position[1], position[2], sunX * sign, sunY * sign)
            val cosine = sunCos * sign
            val phaseR = RAYLEIGH_PHASE * (1.0 + cosine * cosine)
            val denominator = 1.0 + MIE_G * MIE_G - 2.0 * MIE_G * cosine
            val phaseM = ISOTROPIC_PHASE * (1.0 - MIE_G * MIE_G) /
                max(denominator * sqrt(max(denominator, LIGHT_EPSILON)), PHASE_EPSILON)
            val multiple = (MULTIPLE_SCATTER + max(sunY * sign, 0.0) * GROUND_ALBEDO) * ISOTROPIC_PHASE
            for (channel in 0..2) {
                val extinction = BETA_R[channel] * rayleigh + MIE_EXTINCTION * mie + BETA_O[channel] * ozone
                val viewTransmittance = exp(-(optical[channel] + extinction / 2.0))
                val single = BETA_R[channel] * rayleigh * phaseR + MIE_SCATTER * mie * phaseM
                val multi = (BETA_R[channel] * rayleigh + MIE_SCATTER * mie) * multiple
                val tint = if (light == 0) 1.0 else MOON_TINT[channel]
                color[channel] += (single + multi) * viewTransmittance * exp(-lightDepth[channel]) * intensity * tint
            }
        }
    }

    private fun opticalDepth(px: Double, py: Double, pz: Double, lx: Double, ly: Double) {
        val b = px * lx + py * ly
        val radiusSquared = px * px + py * py + pz * pz
        val planetDiscriminant = b * b - radiusSquared + PLANET * PLANET
        if (planetDiscriminant >= 0.0 && -b - sqrt(planetDiscriminant) > 0.0) {
            lightDepth.fill(OCCLUDED_DEPTH)
            return
        }
        val exit = -b + sqrt(max(0.0, b * b - radiusSquared + ATMOSPHERE * ATMOSPHERE))
        var rayleigh = 0.0
        var mie = 0.0
        var ozone = 0.0
        for (step in 0 until LIGHT_STEPS) {
            val start = step.toDouble() / LIGHT_STEPS
            val end = (step + 1).toDouble() / LIGHT_STEPS
            val length = exit * (end * end - start * start)
            val t = exit * start * start + length / 2.0
            val x = px + lx * t
            val y = py + ly * t
            val height = sqrt(x * x + y * y + pz * pz) - PLANET
            if (height < 0.0) {
                lightDepth.fill(OCCLUDED_DEPTH)
                return
            }
            rayleigh += exp(-height / RAYLEIGH_HEIGHT) * length
            mie += exp(-height / MIE_HEIGHT) * length
            ozone += max(0.0, 1.0 - abs(height - OZONE_PEAK) / OZONE_WIDTH) * length
        }
        for (channel in 0..2) {
            lightDepth[channel] = BETA_R[channel] * rayleigh + MIE_EXTINCTION * mie + BETA_O[channel] * ozone
        }
    }

    companion object {
        private const val PLANET = 6371000.0
        private const val ATMOSPHERE = 6471000.0
        private const val OBSERVER_HEIGHT = 100.0
        private const val RGB_CHANNELS = 3
        private const val VIEW_STEPS = 8
        private const val LIGHT_STEPS = 4
        private const val RAYLEIGH_HEIGHT = 8000.0
        private const val MIE_HEIGHT = 1200.0
        private const val OZONE_PEAK = 25000.0
        private const val OZONE_WIDTH = 15000.0
        private const val MIE_EXTINCTION = 4.440e-6
        private const val MIE_SCATTER = 3.996e-6
        private const val MIE_G = 0.76
        private const val ISOTROPIC_PHASE = 1.0 / (4.0 * PI)
        private const val RAYLEIGH_PHASE = 3.0 / (16.0 * PI)
        private const val MULTIPLE_SCATTER = 0.65
        private const val GROUND_ALBEDO = (0.15 + 0.20 + 0.10) * 0.33333
        private const val OCCLUDED_DEPTH = 1.0e10
        private const val LIGHT_EPSILON = 1.0e-5
        private const val PHASE_EPSILON = 1.0e-6
        private val BETA_R = doubleArrayOf(5.802e-6, 13.558e-6, 33.100e-6)
        private val BETA_O = doubleArrayOf(0.650e-6, 1.881e-6, 0.085e-6)
        private val MOON_TINT = doubleArrayOf(0.75, 0.88, 1.15)
    }
}

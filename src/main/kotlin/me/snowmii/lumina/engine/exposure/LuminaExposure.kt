package me.snowmii.lumina.engine.exposure

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import me.snowmii.lumina.LuminaConfig
import org.lwjgl.system.MemoryStack
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

object LuminaExposure : AutoCloseable {
    private const val BUFFER_SIZE = 16L
    private const val MIDDLE_GREY = 0.18f
    private const val MIN_LUMINANCE = 1e-5f
    private const val MAX_LUMINANCE = 1e4f
    private const val EV100_LUMINANCE_SCALE = 8f
    private const val DEFAULT_FRAME_NANOS = 16_666_667L
    private const val NANOS_PER_SECOND = 1_000_000_000f
    private const val MAX_FRAME_SECONDS = 0.25f
    private const val MIN_METER_EV = -16f
    private const val MAX_METER_EV = 16f
    private const val DEFAULT_MIN_EV = -8f
    private const val DEFAULT_MAX_EV = 14f
    private const val ADAPTATION_STRENGTH = 0.85f
    private const val DARK_ADAPTATION_STRENGTH = 0.5f
    private const val MIN_CORRECTION_STOPS = -3f
    private const val MAX_CORRECTION_STOPS = 3f
    private const val MIN_ADAPTATION_SECONDS = 0.01f
    private var buffer: GpuBuffer? = null

    var currentExposure: Float = 1.0f
        private set
    var targetExposure: Float = 1.0f
        private set
    var sceneLuminance: Float = 1.0f
        private set
    var previousLuminance: Float = 1.0f
        private set
    var currentEv100: Float = 0.0f
        private set

    private var lastUpdateNanos: Long = 0L
    private var hasMeasurement = false
    internal var generation = 0L
        private set

    fun buffer(): GpuBuffer {
        val existing = buffer
        if (existing != null) return existing
        return RenderSystem.getDevice().createBuffer(
            { "Lumina exposure settings" },
            GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST,
            BUFFER_SIZE
        ).also { buffer = it }
    }

    fun reset() {
        generation++
        hasMeasurement = false
        currentExposure = 1.0f
        targetExposure = 1.0f
        sceneLuminance = 1.0f
        previousLuminance = 1.0f
        currentEv100 = 0.0f
        lastUpdateNanos = 0L
    }

    internal fun acceptMeteredLuminance(luminance: Float, measurementGeneration: Long) {
        if (measurementGeneration != generation || !luminance.isFinite() || luminance < 0f) return
        sceneLuminance = luminance.coerceIn(MIN_LUMINANCE, MAX_LUMINANCE)
        hasMeasurement = true
    }

    fun update() {
        val now = System.nanoTime()
        val dtNanos = if (lastUpdateNanos == 0L) DEFAULT_FRAME_NANOS else (now - lastUpdateNanos)
        lastUpdateNanos = now
        val dt = (dtNanos / NANOS_PER_SECOND).coerceIn(0f, MAX_FRAME_SECONDS)

        if (!LuminaConfig.autoExposure || !hasMeasurement) {
            val manualExposure = computeManualExposure(LuminaConfig.exposureCompensation.toFloat())
            currentExposure = manualExposure
            targetExposure = manualExposure
            previousLuminance = sceneLuminance
            currentEv100 = log2(EV100_LUMINANCE_SCALE * MIDDLE_GREY / currentExposure)
            uploadToGpu()
            return
        }

        targetExposure = computeTargetExposure(sceneLuminance)
        val step = computeAdaptationStep(
            currentExposure = currentExposure,
            targetExposure = targetExposure,
            sceneLuminance = sceneLuminance,
            previousLuminance = previousLuminance,
            dt = dt,
        )
        currentExposure = step.exposure
        previousLuminance = step.luminance
        currentEv100 = log2(EV100_LUMINANCE_SCALE * MIDDLE_GREY / currentExposure)
        uploadToGpu()
    }

    fun computeManualExposure(exposureCompensation: Float): Float {
        val compensation = if (exposureCompensation.isFinite()) exposureCompensation.coerceIn(
            LuminaConfig.MIN_EXPOSURE_COMPENSATION.toFloat(), LuminaConfig.MAX_EXPOSURE_COMPENSATION.toFloat(),
        ) else 0f
        return 2f.pow(compensation)
    }

    data class AdaptationResult(
        val exposure: Float,
        val luminance: Float,
        val effTau: Float,
        val alpha: Float,
    )

    fun computeTargetExposure(
        sceneLuminance: Float,
        exposureCompensation: Float = LuminaConfig.exposureCompensation.toFloat(),
        minEv: Float = LuminaConfig.minEv.toFloat(),
        maxEv: Float = LuminaConfig.maxEv.toFloat(),
    ): Float {
        val safeLum = if (sceneLuminance.isFinite()) {
            sceneLuminance.coerceIn(MIN_LUMINANCE, MAX_LUMINANCE)
        } else MIDDLE_GREY
        val safeMinEv = if (minEv.isFinite()) minEv.coerceIn(MIN_METER_EV, MAX_METER_EV) else DEFAULT_MIN_EV
        val safeMaxEv = if (maxEv.isFinite()) maxEv.coerceIn(MIN_METER_EV, MAX_METER_EV) else DEFAULT_MAX_EV
        val meteredEv = log2(safeLum).coerceIn(minOf(safeMinEv, safeMaxEv), maxOf(safeMinEv, safeMaxEv))
        // Recover only half the missing stops in dim scenes so interiors retain shade.
        // Bright scenes keep their existing response; dark adaptation is capped at 8x.
        val differenceStops = log2(MIDDLE_GREY) - meteredEv
        val strength = if (differenceStops > 0f) DARK_ADAPTATION_STRENGTH else ADAPTATION_STRENGTH
        val correctionStops = (differenceStops * strength)
            .coerceIn(MIN_CORRECTION_STOPS, MAX_CORRECTION_STOPS)
        return 2f.pow(correctionStops) * computeManualExposure(exposureCompensation)
    }

    fun computeAdaptationStep(
        currentExposure: Float,
        targetExposure: Float,
        sceneLuminance: Float,
        previousLuminance: Float,
        dt: Float,
        tauBright: Float = LuminaConfig.adaptationSpeedBright.toFloat(),
        tauDark: Float = LuminaConfig.adaptationSpeedDark.toFloat(),
    ): AdaptationResult {
        val safeCurrent = if (currentExposure.isFinite() && currentExposure > 0f) currentExposure else 1f
        val safeTarget = if (targetExposure.isFinite() && targetExposure > 0f) targetExposure else safeCurrent
        val safeTauBright = if (tauBright.isFinite()) max(tauBright, MIN_ADAPTATION_SECONDS)
            else LuminaConfig.DEFAULT_ADAPTATION_SPEED_BRIGHT.toFloat()
        val safeTauDark = if (tauDark.isFinite()) max(tauDark, MIN_ADAPTATION_SECONDS)
            else LuminaConfig.DEFAULT_ADAPTATION_SPEED_DARK.toFloat()
        // Choose the speed from the remaining exposure correction, including compensation changes.
        val effTau = if (safeTarget < safeCurrent) safeTauBright else safeTauDark
        val safeDt = if (dt.isFinite()) max(dt, 0f) else 0f
        val alpha = 1.0f - exp(-safeDt / effTau)
        val newExposure = 2f.pow(log2(safeCurrent) + (log2(safeTarget) - log2(safeCurrent)) * alpha)
        val safeLum = if (sceneLuminance.isFinite()) max(sceneLuminance, MIN_LUMINANCE) else MIDDLE_GREY
        val safePrevious = if (previousLuminance.isFinite()) max(previousLuminance, MIN_LUMINANCE) else safeLum
        val newLuminance = 2f.pow(log2(safePrevious) + (log2(safeLum) - log2(safePrevious)) * alpha)
        return AdaptationResult(newExposure, newLuminance, effTau, alpha)
    }

    private fun uploadToGpu() {
        val buf = buffer()
        MemoryStack.stackPush().use { stack ->
            val data = Std140Builder.onStack(stack, BUFFER_SIZE.toInt())
                .putVec4(currentExposure, targetExposure, sceneLuminance, previousLuminance)
                .get()
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buf.slice(), data)
        }
    }

    override fun close() {
        buffer?.close()
        buffer = null
    }
}

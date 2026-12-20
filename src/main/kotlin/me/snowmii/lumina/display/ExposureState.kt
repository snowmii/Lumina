package me.snowmii.lumina.display

import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

class ExposureState {
    var currentExposure: Float = 1.0f
        private set
    var sceneLog2Luminance: Float = 0.0f
        private set
    var generation: Long = 0L
        private set
    var hasMeasurement = false
        private set

    fun reset() {
        generation++
        hasMeasurement = false
        currentExposure = 1.0f
        sceneLog2Luminance = 0.0f
    }

    fun acceptMeteredLog2Luminance(log2Luminance: Float, measurementGeneration: Long) {
        if (measurementGeneration != generation || !log2Luminance.isFinite()) return
        sceneLog2Luminance = log2Luminance.coerceIn(MIN_LOG2_LUMINANCE, MAX_LOG2_LUMINANCE)
        hasMeasurement = true
    }

    fun update(dt: Float, autoExposure: Boolean, exposureCompensation: Float): Float {
        if (!autoExposure || !hasMeasurement) {
            currentExposure = computeManualExposure(exposureCompensation)
            return currentExposure
        }
        val target = computeTargetExposure(sceneLog2Luminance, exposureCompensation)
        currentExposure = adaptExposure(currentExposure, target, dt)
        return currentExposure
    }

    companion object {
        const val MIDDLE_GREY = 0.18f
        const val MIN_LOG2_LUMINANCE = -24f
        const val MAX_LOG2_LUMINANCE = 16f
        const val MIN_COMPENSATION_EV = -4f
        const val MAX_COMPENSATION_EV = 4f
        const val DARK_ADAPTATION_STRENGTH = 0.5f

        private val LOG2_MIDDLE_GREY = log2(MIDDLE_GREY)
        private const val BRIGHT_ADAPTATION_SECONDS = 0.2f
        private const val DARK_ADAPTATION_SECONDS = 1.5f
        private const val ADAPTATION_STRENGTH = 0.85f

        fun computeManualExposure(exposureCompensation: Float): Float {
            val compensation = if (exposureCompensation.isFinite()) {
                exposureCompensation.coerceIn(MIN_COMPENSATION_EV, MAX_COMPENSATION_EV)
            } else 0f
            return 2f.pow(compensation)
        }

        fun computeTargetExposure(log2Luminance: Float, exposureCompensation: Float = 0f): Float {
            val meteredEv = if (log2Luminance.isFinite()) {
                log2Luminance.coerceIn(MIN_LOG2_LUMINANCE, MAX_LOG2_LUMINANCE)
            } else LOG2_MIDDLE_GREY
            val differenceStops = LOG2_MIDDLE_GREY - meteredEv
            val strength = if (differenceStops > 0f) DARK_ADAPTATION_STRENGTH else ADAPTATION_STRENGTH
            return 2f.pow(differenceStops * strength) * computeManualExposure(exposureCompensation)
        }

        fun adaptExposure(currentExposure: Float, targetExposure: Float, dt: Float): Float {
            val safeCurrent = if (currentExposure.isFinite() && currentExposure > 0f) currentExposure else 1f
            val safeTarget = if (targetExposure.isFinite() && targetExposure > 0f) targetExposure else safeCurrent
            val tau = if (safeTarget < safeCurrent) BRIGHT_ADAPTATION_SECONDS else DARK_ADAPTATION_SECONDS
            val safeDt = if (dt.isFinite()) max(dt, 0f) else 0f
            val alpha = 1.0f - exp(-safeDt / tau)
            return 2f.pow(log2(safeCurrent) + (log2(safeTarget) - log2(safeCurrent)) * alpha)
        }
    }
}

package me.snowmii.lumina.engine.exposure

import kotlin.math.log2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LuminaExposureTest {
    private fun target(luminance: Float, compensation: Float = 0f) =
        LuminaExposure.computeTargetExposure(luminance, compensation, -8f, 14f)

    @Test
    fun dimRoomsGetBrighterWithoutMakingNightLookLikeDay() {
        val room = 0.02f
        val night = 0.002f
        val day = 0.8f
        assertTrue(target(room) > 1f, "A dim room must be lifted, not darkened")
        assertTrue(target(day) < 1f, "A bright view must be reduced")
        assertTrue(night * target(night) < room * target(room))
        assertTrue(night * target(night) < day * target(day) * 0.3f)
        assertTrue(target(night) in 4f..8f)
        assertTrue(room * target(room) in 0.05f..0.07f, "Indoor shade must remain below middle grey")
        assertEquals(1f, target(0.18f), 1e-5f)
    }

    @Test
    fun preservesBrightnessOrderingAcrossLightingRange() {
        val luminances = listOf(0f, 0.0001f, 0.002f, 0.02f, 0.18f, 1f, 10f, 100f, 10000f)
        var previousOutput = -1f
        for (luminance in luminances) {
            val exposure = target(luminance)
            assertTrue(exposure in 0.125f..8f)
            val output = luminance * exposure
            assertTrue(output > previousOutput, "Scene brightness ordering lost at $luminance")
            previousOutput = output
        }
        assertEquals(0f, 0f * target(0f), "Exposure must not invent light in total darkness")
    }

    @Test
    fun compensationBrightensInBothAutomaticAndManualModes() {
        for (compensation in listOf(-4f, -1f, 0f, 1f, 4f)) {
            val multiplier = LuminaExposure.computeManualExposure(compensation)
            for (luminance in listOf(0.001f, 0.02f, 0.18f, 10f, 100f)) {
                assertEquals(target(luminance) * multiplier, target(luminance, compensation), 1e-5f)
            }
        }
        assertEquals(2f, LuminaExposure.computeManualExposure(1f))
        assertEquals(0.5f, LuminaExposure.computeManualExposure(-1f))
    }

    @Test
    fun invalidAndReversedLimitsRemainFiniteAndBounded() {
        for (luminance in listOf(-100f, 0f, Float.NaN, Float.POSITIVE_INFINITY, Float.MAX_VALUE)) {
            val exposure = LuminaExposure.computeTargetExposure(luminance, Float.NaN, 14f, -8f)
            assertTrue(exposure.isFinite() && exposure in 0.125f..8f)
        }
        assertEquals(1f, target(Float.NaN))
        assertEquals(1f, LuminaExposure.computeManualExposure(Float.NaN))
    }

    @Test
    fun meteringIgnoresSmallSunDisksAndBlackOutliers() {
        val room = FloatArray(100) { log2(0.02f) }
        repeat(4) { room[it] = log2(10000f) }
        repeat(4) { room[it + 4] = -16f }
        assertEquals(0.02f, meteredLuminance(room)!!, 1e-5f)
        assertTrue(target(meteredLuminance(room)!!) > 1f)
    }

    @Test
    fun deepShadeCanAdaptBeyondTheOldTwoStopLimitWithoutUnboundedCaveGain() {
        assertTrue(target(0.004f) in 4f..8f)
        assertEquals(8f, LuminaExposure.computeTargetExposure(0.00001f, 0f, -16f, 14f), 1e-5f)
        assertEquals(0f, 0f * target(0f))
    }

    @Test
    fun indoorAdaptationPreservesLightingContrastAndBrightSceneResponse() {
        // A fourfold drop in illumination should still halve displayed linear luminance.
        val room = 0.02f * target(0.02f)
        val darkerRoom = 0.005f * target(0.005f)
        assertEquals(room * 0.5f, darkerRoom, 1e-5f)
        assertTrue(room < 0.18f * target(0.18f) * 0.4f)
        assertEquals(0.281423f, target(0.8f), 1e-5f)
    }

    @Test
    fun meteringRespondsToLargeBrightAreasAndRetainsDarkPixels() {
        val values = FloatArray(100) { if (it < 50) log2(0.02f) else log2(2f) }
        assertEquals(0.2f, meteredLuminance(values)!!, 1e-5f)
        assertTrue(target(meteredLuminance(values)!!) < target(0.02f))
        assertTrue(meteredLuminance(FloatArray(100) { -16f })!! < 0.0001f)
        assertNull(meteredLuminance(floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY)))
        assertNull(meteredLuminance(floatArrayOf()))
    }

    @Test
    fun centreWeightingFavoursTheMiddleAndMatchesUniformMetering() {
        // Bright sky across the top third, a dim room below.
        val width = 64
        val values = FloatArray(width * 36) { if (it / width < 12) log2(5f) else log2(0.02f) }
        val uniform = centerWeightedLuminance(values, width, 0f)!!
        val centred = centerWeightedLuminance(values, width, 0.9f)!!
        assertTrue(centred < uniform, "The dim centre must pull exposure toward the room")
        val flat = FloatArray(width * 36) { log2(0.3f) }
        assertEquals(0.3f, centerWeightedLuminance(flat, width, 0.6f)!!, 1e-4f)
        assertNull(centerWeightedLuminance(FloatArray(width) { Float.NaN }, width, 0.6f))
    }

    @Test
    fun adaptationUsesStopsAndRespondsFasterToBrightLight() {
        val bright = step(4f, 1f, 0.2f)
        val dark = step(1f, 4f, 0.2f)
        val brightProgress = (log2(4f) - log2(bright.exposure)) / 2f
        val darkProgress = log2(dark.exposure) / 2f
        assertTrue(brightProgress > 0.6f)
        assertTrue(darkProgress < 0.15f)
        assertTrue(bright.exposure in 1f..4f && dark.exposure in 1f..4f)
    }

    @Test
    fun adaptationDirectionFollowsExposureEvenWhenLuminanceIsUnchanged() {
        // Compensation changes and direction reversals must not use the stale luminance trend.
        val bright = step(4f, 1f, 0.016f)
        val dark = step(1f, 4f, 0.016f)
        assertEquals(0.2f, bright.effTau)
        assertEquals(1.5f, dark.effTau)
    }

    @Test
    fun adaptationIsFrameRateIndependentAndDoesNotOvershoot() {
        for ((start, target) in listOf(4f to 0.125f, 0.125f to 4f)) {
            fun simulate(fps: Int): Float {
                var exposure = start
                repeat(fps * 2) {
                    exposure = step(exposure, target, 1f / fps).exposure
                    assertTrue(exposure in minOf(start, target)..maxOf(start, target))
                }
                return exposure
            }
            assertEquals(simulate(30), simulate(144), 1e-4f)
            assertEquals(step(start, target, 2f).exposure, simulate(60), 1e-4f)
        }
    }

    @Test
    fun invalidTimingAndExposureDoNotPoisonAdaptation() {
        assertEquals(2f, step(2f, 4f, -1f).exposure, 1e-5f)
        assertEquals(2f, step(2f, 4f, Float.NaN).exposure, 1e-5f)
        val result = LuminaExposure.computeAdaptationStep(Float.NaN, Float.POSITIVE_INFINITY,
            Float.NaN, Float.NaN, 0.016f, Float.NaN, Float.NaN)
        assertTrue(result.exposure.isFinite() && result.exposure > 0f)
        assertTrue(result.luminance.isFinite() && result.luminance > 0f)
    }

    @Test
    fun worldResetRejectsPendingReadbackFromPreviousWorld() {
        LuminaExposure.reset()
        val oldGeneration = LuminaExposure.generation
        LuminaExposure.acceptMeteredLuminance(0.02f, oldGeneration)
        assertEquals(0.02f, LuminaExposure.sceneLuminance)
        LuminaExposure.reset()
        LuminaExposure.acceptMeteredLuminance(100f, oldGeneration)
        assertEquals(1f, LuminaExposure.sceneLuminance)
        LuminaExposure.acceptMeteredLuminance(0.1f, LuminaExposure.generation)
        assertEquals(0.1f, LuminaExposure.sceneLuminance)
        LuminaExposure.reset()
    }

    private fun step(current: Float, target: Float, dt: Float) = LuminaExposure.computeAdaptationStep(
        current, target, sceneLuminance = 0.18f, previousLuminance = 0.18f,
        dt = dt, tauBright = 0.2f, tauDark = 1.5f,
    )
}

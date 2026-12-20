package me.snowmii.lumina.display

import kotlin.math.log2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExposureStateTest {
    private fun target(luminance: Float, compensation: Float = 0f) =
        ExposureState.computeTargetExposure(log2(luminance), compensation)

    @Test
    fun dimRoomsGetBrighterWithoutMakingNightLookLikeDay() {
        val room = 0.02f
        val night = 0.002f
        val day = 0.8f
        assertTrue(target(room) > 1f, "A dim room must be lifted, not darkened")
        assertTrue(target(day) < 1f, "A bright view must be reduced")
        assertTrue(night * target(night) < room * target(room))
        assertEquals(1f, target(0.18f), 1e-5f)
    }

    @Test
    fun preservesBrightnessOrderingAcrossLightingRange() {
        val luminances = listOf(0f, 0.0001f, 0.002f, 0.02f, 0.18f, 1f, 10f, 100f, 10000f)
        var previousOutput = -1f
        for (luminance in luminances) {
            val exposure = target(luminance)
            assertTrue(exposure.isFinite() && exposure > 0f)
            val output = luminance * exposure
            assertTrue(output > previousOutput, "Scene brightness ordering lost at $luminance")
            previousOutput = output
        }
    }

    @Test
    fun compensationBrightensInBothAutomaticAndManualModes() {
        for (compensation in listOf(-4f, -1f, 0f, 1f, 4f)) {
            val multiplier = ExposureState.computeManualExposure(compensation)
            for (luminance in listOf(0.001f, 0.02f, 0.18f, 10f, 100f)) {
                assertEquals(target(luminance) * multiplier, target(luminance, compensation), 1e-5f)
            }
        }
        assertEquals(2f, ExposureState.computeManualExposure(1f))
        assertEquals(0.5f, ExposureState.computeManualExposure(-1f))
    }

    @Test
    fun invalidInputsRemainFiniteAndBounded() {
        for (luminance in listOf(-100f, 0f, Float.NaN, Float.POSITIVE_INFINITY, Float.MAX_VALUE)) {
            val exposure = ExposureState.computeTargetExposure(log2(luminance), Float.NaN)
            assertTrue(exposure.isFinite() && exposure > 0f)
        }
        assertEquals(1f, target(Float.NaN))
        assertEquals(1f, ExposureState.computeManualExposure(Float.NaN))
    }

    @Test
    fun adaptationUsesStopsAndRespondsFasterToBrightLight() {
        val bright = ExposureState.adaptExposure(4f, 1f, 0.2f)
        val dark = ExposureState.adaptExposure(1f, 4f, 0.2f)
        val brightProgress = (log2(4f) - log2(bright)) / 2f
        val darkProgress = log2(dark) / 2f
        assertTrue(brightProgress > darkProgress)
        assertTrue(bright in 1f..4f && dark in 1f..4f)
    }

    @Test
    fun adaptationIsFrameRateIndependentAndDoesNotOvershoot() {
        for ((start, goal) in listOf(4f to 0.125f, 0.125f to 4f)) {
            fun simulate(fps: Int): Float {
                var exposure = start
                repeat(fps * 2) {
                    exposure = ExposureState.adaptExposure(exposure, goal, 1f / fps)
                    assertTrue(exposure in minOf(start, goal)..maxOf(start, goal))
                }
                return exposure
            }
            assertEquals(simulate(30), simulate(144), 1e-4f)
            assertEquals(ExposureState.adaptExposure(start, goal, 2f), simulate(60), 1e-4f)
        }
    }

    @Test
    fun invalidTimingAndExposureDoNotPoisonAdaptation() {
        assertEquals(2f, ExposureState.adaptExposure(2f, 4f, -1f), 1e-5f)
        assertEquals(2f, ExposureState.adaptExposure(2f, 4f, Float.NaN), 1e-5f)
        val adapted = ExposureState.adaptExposure(Float.NaN, Float.POSITIVE_INFINITY, 0.016f)
        assertTrue(adapted.isFinite() && adapted > 0f)
    }

    @Test
    fun worldResetRejectsPendingReadbackFromPreviousWorld() {
        val state = ExposureState()
        val oldGeneration = state.generation
        state.acceptMeteredLog2Luminance(log2(0.02f), oldGeneration)
        assertEquals(log2(0.02f), state.sceneLog2Luminance, 1e-5f)
        state.reset()
        assertFalse(state.hasMeasurement)
        val afterReset = state.sceneLog2Luminance
        state.acceptMeteredLog2Luminance(log2(100f), oldGeneration)
        assertEquals(afterReset, state.sceneLog2Luminance, 1e-5f)
        state.acceptMeteredLog2Luminance(log2(0.1f), state.generation)
        assertEquals(log2(0.1f), state.sceneLog2Luminance, 1e-5f)
        assertEquals(1f, state.update(0.016f, autoExposure = false, exposureCompensation = 0f), 1e-5f)
    }
}

package me.snowmii.lumina.frame

import me.snowmii.lumina.display.ExposureState
import me.snowmii.lumina.session.Skylight
import net.minecraft.world.level.MoonPhase
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue

class SkylightTest {
    @Test
    fun twilightIsSharedBySkyAndTransport() {
        val sunset = Skylight.at((Math.PI / 2).toFloat(), MoonPhase.FULL_MOON)
        val twilight = Skylight.at(Math.toRadians(93.0).toFloat(), MoonPhase.FULL_MOON)
        val night = Skylight.at(Math.PI.toFloat(), MoonPhase.FULL_MOON)
        assertTrue(sunset.sunIntensity > 0f)
        assertTrue(twilight.sunIntensity > 0f && twilight.sunIntensity < sunset.sunIntensity)
        assertTrue(night.sunIntensity == 0f && night.moonIntensity > 0f)
    }

    @Test
    fun moonMatchesMeasuredMagnitudes() {
        val sunToFullMoon = 10.0.pow(-0.4 * (FULL_MOON_MAGNITUDE - SUN_MAGNITUDE))
        assertTrue(abs(Skylight.moonShare(MoonPhase.FULL_MOON) / sunToFullMoon - 1.0) < 0.05)
        val quarter = Skylight.moonShare(MoonPhase.FIRST_QUARTER) / Skylight.moonShare(MoonPhase.FULL_MOON)
        assertTrue(abs(quarter - 10.0.pow(-0.4 * QUARTER_MOON_DIMMING)) < 0.02)
        assertTrue(Skylight.moonShare(MoonPhase.NEW_MOON) < Skylight.moonShare(MoonPhase.WAXING_CRESCENT))
    }

    @Test
    fun autoExposedMoonlightLooksAsDarkAsToAnAdaptedEye() {
        fun shown(phase: MoonPhase): Float {
            val grey = ExposureState.MIDDLE_GREY * Skylight.moonLightShare(phase)
            return grey * ExposureState.computeTargetExposure(log2(grey))
        }
        val day = ExposureState.MIDDLE_GREY * ExposureState.computeTargetExposure(log2(ExposureState.MIDDLE_GREY))
        assertTrue(abs(log2(shown(MoonPhase.FULL_MOON) / day) - FULL_MOON_SEEN_STOPS) < 0.3)
        assertTrue(shown(MoonPhase.FULL_MOON) > shown(MoonPhase.FIRST_QUARTER))
        assertTrue(shown(MoonPhase.FIRST_QUARTER) > shown(MoonPhase.WAXING_CRESCENT))
    }

    private companion object {
        const val SUN_MAGNITUDE = -26.74
        const val FULL_MOON_MAGNITUDE = -12.73
        const val QUARTER_MOON_DIMMING = 2.6
        const val FULL_MOON_SEEN_STOPS = -7.0
    }
}

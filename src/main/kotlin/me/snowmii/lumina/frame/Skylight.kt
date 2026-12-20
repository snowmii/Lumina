package me.snowmii.lumina.frame

import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.lumina.setting.LuminaConfig
import net.minecraft.world.level.MoonPhase
import org.joml.Vector3f
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

object Skylight {
    val NO_SKYLIGHT = SkylightFrame(sunDirection = Vector3f(0f, 1f, 0f), sunIntensity = 0f, moonIntensity = 0f)

    val SUN_ANGULAR_RADIUS = asin(SUN_RADIUS_KM / EARTH_SUN_DISTANCE_KM).toFloat()

    /** Full-moon over sun irradiance: the moon's disk reflecting sunlight at its geometric albedo. */
    private val FULL_MOON_SHARE =
        MOON_GEOMETRIC_ALBEDO * solidAngle(asin(MOON_RADIUS_KM / EARTH_MOON_DISTANCE_KM)) / PI

    fun at(minecraftSunAngle: Float, moonPhase: MoonPhase): SkylightFrame {
        val azimuth = Math.toRadians(LuminaConfig.sunAzimuthOffsetDegrees)
        val height = cos(minecraftSunAngle)
        val horizontal = -sin(minecraftSunAngle)
        val sunDir = Vector3f(
            (horizontal * cos(azimuth)).toFloat(),
            height,
            (horizontal * sin(azimuth)).toFloat(),
        )
        val intensity = LuminaConfig.sunIntensityMultiplier.toFloat()
        return SkylightFrame(
            sunDirection = sunDir,
            sunIntensity = twilightVisibility(height) * intensity,
            moonIntensity = twilightVisibility(-height) * intensity * moonLightShare(moonPhase),
        )
    }

    /** Allen's lunar phase law: magnitudes dimmer than full at phase angle α in degrees. */
    fun moonShare(phase: MoonPhase): Float {
        val fromFull = min(phase.index(), MoonPhase.COUNT - phase.index())
        val alpha = 360.0 * fromFull / MoonPhase.COUNT
        val magnitudes = PHASE_LINEAR_MAG_PER_DEGREE * alpha + PHASE_QUARTIC_MAG * alpha.pow(4)
        return (FULL_MOON_SHARE * 10.0.pow(-0.4 * magnitudes)).toFloat()
    }

    /**
     * Moon over sun as it is lit: as bright against the sun as an eye adapted to each sees it (Ward 1994, sunlit
     * middle grey as the day reference), in stops divided by what auto-exposure leaves of a dark scene's gap to
     * middle grey, so exposure's lift in the dark lands the moon there instead of adding to it.
     */
    fun moonLightShare(phase: MoonPhase): Float =
        perceivedShare(moonShare(phase)).pow(1f / (1f - LuminaExposure.DARK_ADAPTATION_STRENGTH))

    private fun perceivedShare(share: Float): Float =
        (share * (thresholdTerm(SUNLIT_GREY_NITS) / thresholdTerm(SUNLIT_GREY_NITS * share)).pow(WARD_EXPONENT)).toFloat()

    private fun thresholdTerm(adaptationNits: Double) = WARD_THRESHOLD + adaptationNits.pow(WARD_ADAPTATION_EXPONENT)

    private fun solidAngle(angularRadius: Double) = 2.0 * PI * (1.0 - cos(angularRadius))

    private fun twilightVisibility(height: Float): Float {
        val t = ((height + 0.105f) / 0.105f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

private const val SUN_RADIUS_KM = 696_340.0
private const val EARTH_SUN_DISTANCE_KM = 149_597_870.7
private const val MOON_RADIUS_KM = 1_737.4
private const val EARTH_MOON_DISTANCE_KM = 384_400.0
private const val MOON_GEOMETRIC_ALBEDO = 0.12
private const val PHASE_LINEAR_MAG_PER_DEGREE = 0.026
private const val PHASE_QUARTIC_MAG = 4e-9
private const val SUN_ILLUMINANCE_LUX = 128_000.0
private val SUNLIT_GREY_NITS = SUN_ILLUMINANCE_LUX * LuminaExposure.MIDDLE_GREY / PI
private const val WARD_THRESHOLD = 1.219
private const val WARD_ADAPTATION_EXPONENT = 0.4
private const val WARD_EXPONENT = 2.5

data class SkylightFrame(
    val sunDirection: Vector3f,
    val sunIntensity: Float,
    val moonIntensity: Float,
)

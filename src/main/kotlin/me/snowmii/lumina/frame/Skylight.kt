package me.snowmii.lumina.frame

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
            moonIntensity = twilightVisibility(-height) * intensity * moonShare(moonPhase),
        )
    }

    /** Allen's lunar phase law: magnitudes dimmer than full at phase angle α in degrees. */
    fun moonShare(phase: MoonPhase): Float {
        val fromFull = min(phase.index(), MoonPhase.COUNT - phase.index())
        val alpha = 360.0 * fromFull / MoonPhase.COUNT
        val magnitudes = PHASE_LINEAR_MAG_PER_DEGREE * alpha + PHASE_QUARTIC_MAG * alpha.pow(4)
        return (FULL_MOON_SHARE * 10.0.pow(-0.4 * magnitudes)).toFloat()
    }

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

data class SkylightFrame(
    val sunDirection: Vector3f,
    val sunIntensity: Float,
    val moonIntensity: Float,
)

package me.snowmii.lumina.frame

import me.snowmii.lumina.setting.LuminaConfig
import org.joml.Vector3f
import kotlin.math.cos
import kotlin.math.sin

object Skylight {
    val NO_SKYLIGHT = SkylightFrame(
        sunDirection = Vector3f(0f, 1f, 0f),
        sunIntensity = 0f,
        moonIntensity = 0f,
        diskAngularRadiusRadians = 0f,
        moonDirection = Vector3f(0f, -1f, 0f),
    )

    fun at(minecraftSunAngle: Float): SkylightFrame {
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
            moonIntensity = twilightVisibility(-height) * intensity * MOON_INTENSITY,
            diskAngularRadiusRadians = Math.toRadians(LuminaConfig.sunDiskSizeDegrees).toFloat(),
            moonDirection = Vector3f(sunDir).negate(),
        )
    }

    private fun twilightVisibility(height: Float): Float {
        val t = ((height + 0.105f) / 0.105f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private const val MOON_INTENSITY = 0.03f
}

data class SkylightFrame(
    val sunDirection: Vector3f,
    val sunIntensity: Float,
    val moonIntensity: Float,
    val diskAngularRadiusRadians: Float,
    val moonDirection: Vector3f,
)

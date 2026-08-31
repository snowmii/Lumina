package me.snowmii.lumina

import org.joml.Vector3f
import kotlin.math.cos
import kotlin.math.sin

/** Celestial state computed at most once for each rendered world frame. */
object Skylight {
    private var cachedFrameIndex = Int.MIN_VALUE
    private var cachedState: SkylightFrame? = null

    fun forFrame(frameIndex: Int, minecraftSunAngle: Float): SkylightFrame {
        cachedState?.takeIf { cachedFrameIndex == frameIndex }?.let { return it }

        val azimuth = Math.toRadians(LuminaConfig.sunAzimuthOffsetDegrees)
        val height = cos(minecraftSunAngle)
        val horizontal = -sin(minecraftSunAngle)
        return SkylightFrame(
            sunDirection = Vector3f(
                (horizontal * cos(azimuth)).toFloat(),
                height,
                (horizontal * sin(azimuth)).toFloat(),
            ),
            sunIntensity = maxOf(height, 0f) * LuminaConfig.sunIntensityMultiplier.toFloat(),
            moonIntensity = maxOf(-height, 0f) * LuminaConfig.sunIntensityMultiplier.toFloat() * MOON_INTENSITY,
            diskAngularRadiusRadians = Math.toRadians(LuminaConfig.sunDiskSizeDegrees).toFloat(),
        ).also {
            cachedFrameIndex = frameIndex
            cachedState = it
        }
    }

    private const val MOON_INTENSITY = 0.03f
}

data class SkylightFrame(
    val sunDirection: Vector3f,
    val sunIntensity: Float,
    val moonIntensity: Float,
    val diskAngularRadiusRadians: Float,
)

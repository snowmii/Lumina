package me.snowmii.lumina

import org.joml.Vector3f
import org.joml.Quaternionf
import kotlin.math.cos
import kotlin.math.sin

/** Celestial state computed at most once for each rendered world frame. */
object Skylight {
    private var cachedFrameIndex = Int.MIN_VALUE
    private var cachedState: SkylightFrame? = null

    val NO_SKYLIGHT = SkylightFrame(
        sunDirection = Vector3f(0f, 1f, 0f),
        sunIntensity = 0f,
        moonIntensity = 0f,
        diskAngularRadiusRadians = 0f,
        moonDirection = Vector3f(0f, -1f, 0f),
    )

    private var cachedAzimuthOffset = Double.NaN
    private val cachedSkyRotation = Quaternionf()

    /** Apply before vanilla's -90 degree yaw and time-of-day pitch. */
    @JvmStatic
    fun skyRotation(): Quaternionf {
        val currentOffset = LuminaConfig.sunAzimuthOffsetDegrees
        if (currentOffset != cachedAzimuthOffset) {
            cachedAzimuthOffset = currentOffset
            cachedSkyRotation.rotationY(-Math.toRadians(currentOffset).toFloat())
        }
        return cachedSkyRotation
    }

    fun forFrame(frameIndex: Int, minecraftSunAngle: Float): SkylightFrame {
        cachedState?.takeIf { cachedFrameIndex == frameIndex }?.let { return it }

        val azimuth = Math.toRadians(LuminaConfig.sunAzimuthOffsetDegrees)
        val height = cos(minecraftSunAngle)
        val horizontal = -sin(minecraftSunAngle)
        val sunDir = Vector3f(
            (horizontal * cos(azimuth)).toFloat(),
            height,
            (horizontal * sin(azimuth)).toFloat(),
        )
        val moonDir = Vector3f(-sunDir.x, -sunDir.y, -sunDir.z)
        val intensity = LuminaConfig.sunIntensityMultiplier.toFloat()
        return SkylightFrame(
            sunDirection = sunDir,
            // The atmosphere handles extinction and the planet's shadow. Keep the source
            // alive through civil twilight instead of switching it off at the horizon.
            sunIntensity = twilightVisibility(height) * intensity,
            moonIntensity = twilightVisibility(-height) * intensity * MOON_INTENSITY,
            diskAngularRadiusRadians = Math.toRadians(LuminaConfig.sunDiskSizeDegrees).toFloat(),
            moonDirection = moonDir,
        ).also {
            cachedFrameIndex = frameIndex
            cachedState = it
        }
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
    val moonDirection: Vector3f = Vector3f(-sunDirection.x, -sunDirection.y, -sunDirection.z),
)

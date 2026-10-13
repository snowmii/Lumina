package me.snowmii.lumina

import org.joml.Matrix4f
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SkylightTest {
    @Test
    fun renderedSunMatchesLightingDirectionAcrossDayAndAzimuth() {
        val original = LuminaConfig.sunAzimuthOffsetDegrees
        try {
            var frame = 10000
            for (azimuth in listOf(-180.0, -90.0, 0.0, 45.0, 90.0, 180.0)) {
                LuminaConfig.sunAzimuthOffsetDegrees = azimuth
                for (angle in listOf(0f, 0.4f, 1.57f, 3.14f, 4.71f)) {
                    val rendered = Matrix4f().rotate(Skylight.skyRotation())
                        .rotateY(-Math.PI.toFloat() / 2f).rotateX(angle)
                        .transformDirection(Vector3f(0f, 1f, 0f))
                    val lighting = Skylight.forFrame(frame++, angle).sunDirection
                    // JOML's cosine-from-sine loses a few ULPs near the horizon.
                    assertTrue(rendered.distance(lighting) < 1e-4f, "$azimuth / $angle: $rendered != $lighting")
                }
            }
        } finally {
            LuminaConfig.sunAzimuthOffsetDegrees = original
        }
    }

    @Test
    fun celestialStateIsComputedOncePerFrame() {
        val first = Skylight.forFrame(100, 0f)
        val reused = Skylight.forFrame(100, 1f)
        val next = Skylight.forFrame(101, 1f)

        assertSame(first, reused)
        assertNotSame(first, next)
        assertTrue(first.sunIntensity > 0f)
        assertTrue(next.moonIntensity == 0f)
    }

    @Test
    fun twilightIsSharedBySkyAndTransport() {
        val sunset = Skylight.forFrame(110, (Math.PI / 2).toFloat())
        val twilight = Skylight.forFrame(111, Math.toRadians(93.0).toFloat())
        val night = Skylight.forFrame(112, Math.PI.toFloat())
        assertTrue(sunset.sunIntensity > 0f)
        assertTrue(twilight.sunIntensity > 0f && twilight.sunIntensity < sunset.sunIntensity)
        assertTrue(night.sunIntensity == 0f && night.moonIntensity > 0f)
        assertSame(night, Skylight.forFrame(112, Math.PI.toFloat()))
    }
}

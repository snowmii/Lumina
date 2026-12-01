package me.snowmii.lumina.frame

import kotlin.test.Test
import kotlin.test.assertTrue

class SkylightTest {
    @Test
    fun twilightIsSharedBySkyAndTransport() {
        val sunset = Skylight.forFrame(110, (Math.PI / 2).toFloat())
        val twilight = Skylight.forFrame(111, Math.toRadians(93.0).toFloat())
        val night = Skylight.forFrame(112, Math.PI.toFloat())
        assertTrue(sunset.sunIntensity > 0f)
        assertTrue(twilight.sunIntensity > 0f && twilight.sunIntensity < sunset.sunIntensity)
        assertTrue(night.sunIntensity == 0f && night.moonIntensity > 0f)
    }
}

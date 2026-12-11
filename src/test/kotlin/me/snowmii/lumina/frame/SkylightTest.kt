package me.snowmii.lumina.frame

import kotlin.test.Test
import kotlin.test.assertTrue

class SkylightTest {
    @Test
    fun twilightIsSharedBySkyAndTransport() {
        val sunset = Skylight.at((Math.PI / 2).toFloat())
        val twilight = Skylight.at(Math.toRadians(93.0).toFloat())
        val night = Skylight.at(Math.PI.toFloat())
        assertTrue(sunset.sunIntensity > 0f)
        assertTrue(twilight.sunIntensity > 0f && twilight.sunIntensity < sunset.sunIntensity)
        assertTrue(night.sunIntensity == 0f && night.moonIntensity > 0f)
    }
}

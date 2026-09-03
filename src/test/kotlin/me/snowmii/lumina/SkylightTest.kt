package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SkylightTest {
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
}

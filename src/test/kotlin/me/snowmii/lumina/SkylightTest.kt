package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertContains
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

    @Test
    fun skylightFallbackFadesWithAngularDistanceFromSun() {
        val glsl = requireNotNull(
            javaClass.getResourceAsStream("/assets/lumina/shaders/include/skylight.glsl")
        ).bufferedReader().use { it.readText() }

        assertContains(glsl, "vec3 sun = normalize(sunDirection);")
        assertContains(glsl, "if (cosineFromSun <= 0.0) return vec3(0.0);")
        assertContains(glsl, "float angleError = acos(clamp(cosineFromSun, 0.0, 1.0));")
        assertContains(glsl, "1.0 / (1.0 + angleError * angleError)")
        assertContains(glsl, "return LUMINA_SUN_COLOR * max(sunIntensity, 0.0) * 0.1;")
        kotlin.test.assertFalse(glsl.contains("skyColorSrgb"))

        val taker = requireNotNull(
            javaClass.getResourceAsStream("/assets/lumina/shaders/taker_gi_hw.comp")
        ).bufferedReader().use { it.readText() }
        assertContains(taker, "terminal = skyThroughput * luminaSkylight(")
        assertContains(taker, "direction, sunDirection.xyz, celestialParams.x")
    }
}

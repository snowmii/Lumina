package me.snowmii.lumina.scene

import org.joml.Matrix4f
import kotlin.test.Test
import kotlin.test.assertEquals

class SurfaceLayersTest {
    private val body = SurfaceLayers.hashBounds(-4f, 0f, -2f, 4f, 12f, 2f)
    private val armor = SurfaceLayers.hashBounds(-5f, -1f, -3f, 5f, 13f, 3f)
    private val leaf = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f)

    @Test
    fun `clothes and trims lie above the body, armour has its own place`() {
        val layers = SurfaceLayers()
        val here = Matrix4f().translation(1f, 2f, 3f)
        assertEquals(listOf(0, 0, 1, 2), listOf(body, armor, body, body).map { layers.below(it, here) })
        assertEquals(0, layers.below(body, Matrix4f(here).rotateY(1f)))
        layers.clear()
        assertEquals(0, layers.below(body, here))
    }

    @Test
    fun `a quad covers the one below whichever corner it starts from, but not its own back`() {
        val layers = SurfaceLayers()
        val turned = FloatArray(12) { leaf[(it + 6) % 12] }
        val back = FloatArray(12) { leaf[(3 - it / 3) * 3 + it % 3] }
        assertEquals(listOf(0, 1, 0, 2), listOf(leaf, turned, back, leaf).map(layers::below))
    }
}

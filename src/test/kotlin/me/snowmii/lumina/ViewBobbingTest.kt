package me.snowmii.lumina

import me.snowmii.lumina.session.effectiveEyeInView
import org.joml.Matrix4f
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals

class ViewBobbingTest {
    @Test
    fun recoversEffectiveEyeFromBobbedProjection() {
        val projection = Matrix4f().perspective(Math.toRadians(70.0).toFloat(), 16f / 9f, 0.05f, 256f)
        val bob = Matrix4f().translate(0.1f, -0.2f, 0f).rotateZ(0.03f)
        val renderedProjection = Matrix4f(projection).mul(bob)

        val eye = effectiveEyeInView(projection, renderedProjection)
        val expected = bob.invert(Matrix4f()).transformPosition(Vector3f())
        assertEquals(expected.x, eye.x, 1e-5f)
        assertEquals(expected.y, eye.y, 1e-5f)
        assertEquals(expected.z, eye.z, 1e-5f)
    }
}

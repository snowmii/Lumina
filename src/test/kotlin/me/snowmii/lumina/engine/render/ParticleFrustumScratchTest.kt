package me.snowmii.lumina.engine.render

import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.world.phys.AABB
import org.joml.Matrix4f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class ParticleFrustumScratchTest {
    @Test
    fun `refreshes projection and camera state without mutating source frustum`() {
        val scratch = ParticleFrustumScratch()
        val firstSource = frustum(fovDegrees = 100f, cameraX = 0.0)
        val first = scratch.initialize(Frustum(firstSource))
        first.offset(-3f)
        val boxes = listOf(
            AABB(6.9, -0.1, -5.1, 7.1, 0.1, -4.9),
            AABB(10.9, -0.1, -5.1, 11.1, 0.1, -4.9),
            AABB(6.9, -0.1, -10.1, 7.1, 0.1, -9.9),
            AABB(6.9, -0.1, 0.9, 7.1, 0.1, 1.1),
        )
        val firstVisibility = boxes.map(first::isVisible)

        val secondSource = frustum(fovDegrees = 24f, cameraX = 7.0)
        val sourceCameraX = secondSource.camX
        val sourceCameraY = secondSource.camY
        val sourceCameraZ = secondSource.camZ
        val expected = Frustum(secondSource).offset(-3f)

        val reused = scratch.updateFrom(secondSource).offset(-3f)

        assertSame(first, reused)
        assertNotSame(secondSource, reused)
        assertEquals(sourceCameraX, secondSource.camX)
        assertEquals(sourceCameraY, secondSource.camY)
        assertEquals(sourceCameraZ, secondSource.camZ)
        assertEquals(expected.camX, reused.camX)
        assertEquals(expected.camY, reused.camY)
        assertEquals(expected.camZ, reused.camZ)
        assertEquals(boxes.map(expected::isVisible), boxes.map(reused::isVisible))
        assertNotEquals(firstVisibility, boxes.map(expected::isVisible))
    }

    private fun frustum(fovDegrees: Float, cameraX: Double): Frustum {
        val projection = Matrix4f().perspective(Math.toRadians(fovDegrees.toDouble()).toFloat(), 1f, 0.1f, 100f)
        val result = Frustum(Matrix4f(), projection)
        result.prepare(cameraX, 0.0, 0.0)
        return result
    }
}

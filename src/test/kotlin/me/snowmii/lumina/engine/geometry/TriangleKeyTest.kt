package me.snowmii.lumina.engine.geometry

import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class TriangleKeyTest {
    @Test
    fun windingIsIgnoredButUvLayerAndHashCollisionsRemainDistinct() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val layer = ChunkSectionLayer.entries.first()
        val key = GeometryCapture.triangleKey(vertices, uv, 0, 1, 2, layer)
        assertEquals(key, GeometryCapture.triangleKey(vertices, uv, 2, 1, 0, layer))
        assertNotEquals(key, GeometryCapture.triangleKey(vertices, uv.copyOf().also { it[0] = 0.5f }, 0, 1, 2, layer))
        assertNotEquals(key, GeometryCapture.triangleKey(vertices, uv, 0, 1, 2, null))
        val collisionA = TriangleKey(layer, intArrayOf(0, 31))
        val collisionB = TriangleKey(layer, intArrayOf(1, 0))
        assertEquals(collisionA.hashCode(), collisionB.hashCode())
        assertNotEquals(collisionA, collisionB)
    }
}

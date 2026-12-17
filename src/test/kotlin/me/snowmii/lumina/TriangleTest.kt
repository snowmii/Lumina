package me.snowmii.lumina

import me.snowmii.lumina.engine.accel.terrain.PackedTriangles
import me.snowmii.lumina.engine.accel.terrain.PackedTrianglesBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TriangleTest {

    private val boundaryQuad = floatArrayOf(
        1f, 0f, 0f,
        1f, 1f, 0f,
        1f, 1f, 1f,
        1f, 0f, 1f,
    )

    @Test
    fun `builder preserves translucent metadata`() {
        val builder = PackedTrianglesBuilder()

        builder.appendTri(boundaryQuad, FloatArray(8), FloatArray(12) { 1f }, 0, 1, 2, false, true, 0f, 0)

        assertTrue(PackedTriangles.translucent(builder.borrowHw().meta[0]))
    }

    @Test
    fun `builder preserves opposite winding and deduplicates cyclic winding`() {
        val builder = PackedTrianglesBuilder()
        val uvs = FloatArray(8)

        val colors = FloatArray(12) { 1f }
        builder.appendTri(boundaryQuad, uvs, colors, 0, 1, 2, true, false, 0f, 0)
        builder.appendTri(boundaryQuad, uvs, colors, 1, 2, 0, true, false, 0f, 0)
        builder.appendTri(boundaryQuad, uvs, colors, 2, 1, 0, false, true, 0f, 0)

        assertEquals(2, builder.borrowHw().count)
    }

}

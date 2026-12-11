package me.snowmii.lumina

import me.snowmii.lumina.engine.accel.terrain.EmitterCells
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
    fun `partial models boost flux above full blocks at the same light level`() {
        val cells = EmitterCells()
        cells.add(1, 14f / 15f, 0.078f, 1f, onBoundary = false)
        cells.add(1, 14f / 15f, 0.078f, 1f, onBoundary = false)
        val torch = cells.emission(1)
        assertTrue(torch > 14f / 15f)
        cells.add(2, 1f, 1f, 0.26f, onBoundary = true)
        cells.add(2, 1f, 1f, 0f, onBoundary = true)
        assertEquals(1f, cells.emission(2))
        cells.add(3, 0.2f, 1f, 0.001f, onBoundary = true)
        assertEquals(0.2f, cells.emission(3))
        cells.add(4, 0f, 1f, 0.001f, onBoundary = false)
        assertEquals(1f, cells.emission(4))
        cells.clear()
        cells.add(1, 1f, 1f, 0.5f, onBoundary = true)
        assertEquals(1f, cells.emission(1))
    }

    @Test
    fun `partial model without glow texels stays at its base level`() {
        val cells = EmitterCells()
        cells.add(7, 1f, 0.1f, 0f, onBoundary = false)
        assertEquals(1f, cells.emission(7))
        cells.clear()
        cells.add(7, 1f, 0.1f, 0.3f, onBoundary = false)
        assertTrue(cells.emission(7) > 1f)
    }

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

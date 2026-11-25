package me.snowmii.lumina

import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.geometry.QuadCells
import me.snowmii.lumina.engine.geometry.EmitterCells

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
    fun `emission resolves per texel and partial models carry their light level's flux`() {
        val cells = EmitterCells()
        cells.add(1, 14f / 15f, 0.078f, 1f, onBoundary = false)
        cells.add(1, 14f / 15f, 0.078f, 1f, onBoundary = false)
        val torch = cells.emission(1)
        assertTrue(torch < 0f)
        assertEquals(14f / 15f * 6f * 0.277f, -torch * 2f * 0.078f, 1e-4f)
        cells.add(2, 1f, 1f, 0.26f, onBoundary = true)
        cells.add(2, 1f, 1f, 0f, onBoundary = true)
        assertEquals(-1f, cells.emission(2))
        cells.add(3, 0.2f, 1f, 0.001f, onBoundary = true)
        assertEquals(-0.2f, cells.emission(3))
        cells.add(4, 0f, 1f, 0.001f, onBoundary = false)
        assertEquals(-1f, cells.emission(4))
        cells.clear()
        cells.add(1, 1f, 1f, 0.5f, onBoundary = true)
        assertEquals(-1f, cells.emission(1))

        val builder = PackedTrianglesBuilder()
        builder.appendTri(boundaryQuad, FloatArray(8), FloatArray(12) { 1f }, 0, 1, 2, true, false, 1f, 1)
        builder.resolveEmission { -0.5f }
        assertEquals(-0.5f, builder.buildHw().posUvLight[15])
    }

    @Test
    fun `partial model without glow texels stays per texel at its level`() {
        val cells = EmitterCells()
        cells.add(7, 1f, 0.1f, 0f, onBoundary = false)
        assertEquals(-1f, cells.emission(7))
        cells.clear()
        cells.add(7, 1f, 0.1f, 0.3f, onBoundary = false)
        assertTrue(cells.emission(7) < -1f)
    }

    @Test
    fun `emitter cells never resolve positive`() {
        val cells = EmitterCells()
        var cell = 0
        for (level in floatArrayOf(0f, 0.2f, 1f)) for (coverage in floatArrayOf(0f, 0.001f, 1f)) {
            for (onBoundary in listOf(true, false)) {
                cells.add(cell, level, 0.1f, coverage, onBoundary)
                assertTrue(cells.emission(cell) < 0f, "level $level coverage $coverage boundary $onBoundary")
                cell++
            }
        }
    }

    @Test
    fun `quad cells straddle the face along its normal`() {
        val cells = QuadCells().of(boundaryQuad)
        assertEquals(listOf(0, 0, 0, 1, 0, 0), listOf(cells.bx, cells.by, cells.bz, cells.fx, cells.fy, cells.fz))
        assertEquals(0, cells.emitterCell)
        assertTrue(!cells.flat)
    }

    @Test
    fun `builder preserves translucent metadata`() {
        val builder = PackedTrianglesBuilder()

        builder.appendTri(boundaryQuad, FloatArray(8), FloatArray(12) { 1f }, 0, 1, 2, false, true, 0f, 0)

        assertTrue(PackedTriangles.translucent(builder.buildHw().meta[0]))
    }

    @Test
    fun `builder removes reversed duplicate triangles`() {
        val builder = PackedTrianglesBuilder()
        val uvs = FloatArray(8)

        val colors = FloatArray(12) { 1f }
        builder.appendTri(boundaryQuad, uvs, colors, 0, 1, 2, true, false, 0f, 0)
        builder.appendTri(boundaryQuad, uvs, colors, 2, 1, 0, false, true, 0f, 0)

        assertEquals(1, builder.buildHw().count)
    }

}

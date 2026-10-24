package me.snowmii.lumina

import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.geometry.EmissiveCellResolver
import me.snowmii.lumina.engine.geometry.EmitterCells
import me.snowmii.lumina.engine.material.vanillaEmissionWeight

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
    fun `cutout emitter maps past solid support`() {
        val solid = ByteArray(4096).also { it[0] = 1 }
        val occupied = ByteArray(4096).also { it[0] = 1; it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 7f }

        assertEquals(1, EmissiveCellResolver.emissiveCellIndex(boundaryQuad, false, false, solid, occupied, emission))
    }

    @Test
    fun `fluid emitter maps past empty side`() {
        val solid = ByteArray(4096)
        val occupied = ByteArray(4096).also { it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(1, EmissiveCellResolver.emissiveCellIndex(boundaryQuad, false, false, solid, occupied, emission))
    }

    @Test
    fun `solid quad does not inherit adjacent emitter`() {
        val solid = ByteArray(4096).also { it[0] = 1; it[1] = 1 }
        val occupied = ByteArray(4096).also { it[0] = 1; it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(0, EmissiveCellResolver.emissiveCellIndex(boundaryQuad, true, false, solid, occupied, emission))
    }

    @Test
    fun `translucent quad does not inherit adjacent emitter`() {
        val solid = ByteArray(4096)
        val occupied = ByteArray(4096).also { it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(
            0,
            EmissiveCellResolver.emissiveCellIndex(boundaryQuad, false, true, solid, occupied, emission),
        )
    }


    @Test
    fun `emission resolves per texel and partial models carry their light level's flux`() {
        val cells = EmitterCells()
        // Torch: inner faces, flame covers 30% -> per texel, boosted to 14/15 of a glowstone's emissive area.
        cells.add(1, 14f / 15f, false, 0.078f, 0.3f, onBoundary = false)
        cells.add(1, 14f / 15f, false, 0.078f, 0.3f, onBoundary = false)
        val torch = cells.emission(1)
        assertTrue(torch < 0f)
        assertEquals(14f / 15f * 6f * 0.277f, -torch * 2f * 0.078f * 0.3f, 1e-4f)
        // Full cube (jack o'lantern): face texels only, never boosted, sides carry no weight.
        cells.add(2, 1f, false, 1f, 0.26f, onBoundary = true)
        cells.add(2, 1f, false, 1f, 0f, onBoundary = true)
        assertEquals(-1f, cells.emission(2))
        // Dark vanilla emitter (magma): no glow texels -> uniform.
        cells.add(3, 0.2f, false, 1f, 0.001f, onBoundary = true)
        assertEquals(0.2f, cells.emission(3))
        // LabPBR on a block without light: per texel at x1, even when sparse.
        cells.add(4, 0f, true, 1f, 0.001f, onBoundary = false)
        assertEquals(-1f, cells.emission(4))
        cells.clear()
        cells.add(1, 1f, false, 1f, 0.5f, onBoundary = true)
        assertEquals(-1f, cells.emission(1))

        val builder = PackedTrianglesBuilder()
        builder.appendTri(boundaryQuad, FloatArray(8), FloatArray(12) { 1f }, 0, 1, 2, true, false, 1f, 1)
        builder.resolveEmission { -0.5f }
        assertEquals(-0.5f, builder.buildHw().posUvLight[15])
    }

    @Test
    fun `vanilla rule keeps pumpkin dark and flames bright`() {
        assertEquals(0f, vanillaEmissionWeight(0xFFE3901D.toInt())) // pumpkin_side orange
        assertEquals(0f, vanillaEmissionWeight(0xFF6B5132.toInt())) // campfire log brown
        assertEquals(1f, vanillaEmissionWeight(0xFFFFF5B0.toInt())) // torch flame
        assertEquals(0f, vanillaEmissionWeight(0x00FFFFFF)) // transparent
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

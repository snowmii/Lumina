package me.snowmii.lumina

import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.geometry.Triangle
import me.snowmii.lumina.engine.geometry.canonicalCellIndex
import me.snowmii.lumina.engine.geometry.normalizedLightLevel
import me.snowmii.lumina.engine.geometry.packBlockLight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TriangleTest {
    @Test
    fun `captured block light clamps to vanilla range`() {
        assertEquals(0, packBlockLight(-1).toInt())
        assertEquals(12, packBlockLight(12).toInt())
        assertEquals(15, packBlockLight(99).toInt())
    }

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

        assertEquals(1, Triangle.emissiveCellIndex(boundaryQuad, false, false, solid, occupied, emission))
    }

    @Test
    fun `fluid emitter maps past empty side`() {
        val solid = ByteArray(4096)
        val occupied = ByteArray(4096).also { it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(1, Triangle.emissiveCellIndex(boundaryQuad, false, false, solid, occupied, emission))
    }

    @Test
    fun `solid quad does not inherit adjacent emitter`() {
        val solid = ByteArray(4096).also { it[0] = 1; it[1] = 1 }
        val occupied = ByteArray(4096).also { it[0] = 1; it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(0, Triangle.emissiveCellIndex(boundaryQuad, true, false, solid, occupied, emission))
    }

    @Test
    fun `translucent quad does not inherit adjacent emitter`() {
        val solid = ByteArray(4096)
        val occupied = ByteArray(4096).also { it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(
            0,
            Triangle.emissiveCellIndex(boundaryQuad, false, true, solid, occupied, emission),
        )
    }

    @Test
    fun `canonical geometry gets emission from owning placement`() {
        assertEquals(0, canonicalCellIndex(0f, 0f, 0f))
        assertEquals(1, canonicalCellIndex(1f, 0f, 0f))
    }

    @Test
    fun `pbr emission is encoded separately from vanilla fallback`() {
        assertEquals(14f / 15f, normalizedLightLevel(0f, 14f), 1e-6f)
        val encodedPbr = normalizedLightLevel(0.35f, 15f)
        assertEquals(-0.35f, encodedPbr, 1e-6f)

        val builder = PackedTrianglesBuilder()
        builder.appendTri(boundaryQuad, FloatArray(8), FloatArray(12) { 1f }, 0, 1, 2, true, false, encodedPbr, 0)
        assertEquals(encodedPbr, builder.buildHw().posUvLight[15])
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

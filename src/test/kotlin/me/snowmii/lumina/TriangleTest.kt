package me.snowmii.lumina
import me.snowmii.lumina.engine.*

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
    fun `builder preserves translucent metadata`() {
        val builder = PackedTrianglesBuilder()

        builder.appendTri(boundaryQuad, FloatArray(8), 0, 1, 2, false, true, 0f, 0)

        assertTrue(PackedTriangles.translucent(builder.buildHw().meta[0]))
    }

    @Test
    fun `builder removes reversed duplicate triangles`() {
        val builder = PackedTrianglesBuilder()
        val uvs = FloatArray(8)

        builder.appendTri(boundaryQuad, uvs, 0, 1, 2, true, false, 0f, 0)
        builder.appendTri(boundaryQuad, uvs, 2, 1, 0, false, true, 0f, 0)

        assertEquals(1, builder.buildHw().count)
    }

}

package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertEquals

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

        assertEquals(1, Triangle.emissiveCellIndex(boundaryQuad, false, solid, occupied, emission))
    }

    @Test
    fun `fluid emitter maps past empty side`() {
        val solid = ByteArray(4096)
        val occupied = ByteArray(4096).also { it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(1, Triangle.emissiveCellIndex(boundaryQuad, false, solid, occupied, emission))
    }

    @Test
    fun `solid quad does not inherit adjacent emitter`() {
        val solid = ByteArray(4096).also { it[0] = 1; it[1] = 1 }
        val occupied = ByteArray(4096).also { it[0] = 1; it[1] = 1 }
        val emission = FloatArray(4096).also { it[1] = 15f }

        assertEquals(0, Triangle.emissiveCellIndex(boundaryQuad, true, solid, occupied, emission))
    }

}

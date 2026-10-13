package me.snowmii.lumina.engine.geometry

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TriangleRecordTest {
    @Test
    fun recordRoundTripsGeometryAndShading() {
        val out = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(
            out, 0,
            TriangleRecord.LAYER_CUTOUT,
            0.05f, 0.05f, 0.95f, 0.05f, 0.05f, 0.95f,
            0f, 0f, 1f,
            emissionLevel = 7f,
            tintR = 0.2f, tintG = 0.4f, tintB = 0.6f,
            handedness = -1f,
        )
        assertEquals(0.05f, Float.fromBits(out[0]))
        assertEquals(0.95f, Float.fromBits(out[2]))
        assertEquals(0.95f, Float.fromBits(out[5]))
        val flags = out[6]
        assertEquals(TriangleRecord.LAYER_CUTOUT, flags and TriangleRecord.LAYER_MASK)
        assertTrue(flags and TriangleRecord.FLAG_LEFT_HANDED != 0)
        assertEquals(0, flags and TriangleRecord.FLAG_PLACEMENT_SHADING)
        assertEquals(7f, Float.fromBits(out[7]))
        assertEquals(0f, TriangleRecord.unpackSnorm16(out[8], high = false))
        assertEquals(0f, TriangleRecord.unpackSnorm16(out[8], high = true))
        assertEquals(1f, TriangleRecord.unpackSnorm16(out[9], high = false))
        assertEquals(0f, TriangleRecord.unpackSnorm16(out[9], high = true))
        assertTrue(abs(TriangleRecord.unpackUnorm8(out[11], 0) - 0.2f) < 1f / 255f)
        assertTrue(abs(TriangleRecord.unpackUnorm8(out[11], 1) - 0.4f) < 1f / 255f)
        assertTrue(abs(TriangleRecord.unpackUnorm8(out[11], 2) - 0.6f) < 1f / 255f)
    }

    @Test
    fun snormPackingMatchesGlslSemantics() {
        // GLSL packSnorm2x16: round(clamp(v, -1, 1) * 32767)
        assertEquals(0x7FFF, TriangleRecord.packSnorm2x16(1f, 0f))
        assertEquals(0x8001, TriangleRecord.packSnorm2x16(-1f, 0f))
        assertEquals(0x7FFF shl 16, TriangleRecord.packSnorm2x16(0f, 2f))
        val packed = TriangleRecord.packSnorm2x16(0.5f, -0.25f)
        assertTrue(abs(TriangleRecord.unpackSnorm16(packed, false) - 0.5f) < 1e-4f)
        assertTrue(abs(TriangleRecord.unpackSnorm16(packed, true) + 0.25f) < 1e-4f)
        assertEquals(0x00FF00FF, TriangleRecord.packUnorm4x8(1f, 0f, 1f, 0f))
    }

    @Test
    fun geometricNormalIsAccurateUnitLengthCrossProduct() {
        val normal = FloatArray(3)
        // CCW facing -Y: (0,0,0) -> (1,0,0) -> (0,0,1)
        TriangleRecord.geometricNormal(
            0f, 0f, 0f,
            1f, 0f, 0f,
            0f, 0f, 1f,
            normal,
        )
        assertEquals(0f, normal[0], 1e-6f)
        assertEquals(-1f, normal[1], 1e-6f)
        assertEquals(0f, normal[2], 1e-6f)

        // CCW facing +Y: (0,0,0) -> (0,0,1) -> (1,0,0)
        TriangleRecord.geometricNormal(
            0f, 0f, 0f,
            0f, 0f, 1f,
            1f, 0f, 0f,
            normal,
        )
        assertEquals(0f, normal[0], 1e-6f)
        assertEquals(1f, normal[1], 1e-6f)
        assertEquals(0f, normal[2], 1e-6f)
    }




    private fun assertEquals(expected: Float, actual: Float, tolerance: Float) {
        assertTrue(abs(expected - actual) <= tolerance, "expected $expected but was $actual")
    }
}

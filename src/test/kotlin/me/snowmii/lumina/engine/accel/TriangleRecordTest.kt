package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.TriangleRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TriangleRecordTest {
    @Test
    fun recordRoundTripsGeometryAndShading() {
        val out = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(
            out, 0,
            TriangleRecord.LAYER_CUTOUT,
            0.75f, 0.5f, 1f, 0.5f, 0.75f, 1f,
            0f, 0f, 1f,
            emissionLevel = -2.5f,
            tintR = 0.2f, tintG = 0.4f, tintB = 0.6f,
            handedness = -1f,
        )
        assertEquals(1f, TriangleRecord.u(TriangleRecord.packedUv(out, 0, 1)))
        assertEquals(1f, TriangleRecord.v(TriangleRecord.packedUv(out, 0, 2)))
        val flags = TriangleRecord.flags(out, 0)
        assertEquals(TriangleRecord.LAYER_CUTOUT, flags and TriangleRecord.LAYER_MASK)
        assertTrue(flags and TriangleRecord.FLAG_LEFT_HANDED != 0)
        assertEquals(-2.5f, TriangleRecord.emission(out, 0))
        for ((channel, expected) in listOf(0.2f, 0.4f, 0.6f).withIndex()) {
            val actual = ((TriangleRecord.tint(out, 0) ushr (channel * 8)) and 0xFF) / 255f
            assertEquals(expected, actual, 1f / 255f)
        }
        assertEquals(0, flags and TriangleRecord.FLAG_TANGENT)
    }

    @Test
    fun fourCornerRainReachAndSecondTriFlagRoundTrip() {
        val out = IntArray(TriangleRecord.UINTS)
        val rainReach = 3 or (7 shl 4) or (11 shl 8) or (15 shl 12)
        TriangleRecord.write(
            out, 0,
            TriangleRecord.LAYER_SOLID,
            0f, 0f, 1f, 0f, 1f, 1f,
            0f, 1f, 0f,
            faceFlags = TriangleRecord.FLAG_QUAD_SECOND_TRI,
            rainReach = rainReach,
        )
        val flags = TriangleRecord.flags(out, 0)
        assertTrue(flags and TriangleRecord.FLAG_QUAD_SECOND_TRI != 0)
        assertEquals(rainReach, flags ushr Short.SIZE_BITS)
        assertEquals(255, (TriangleRecord.tint(out, 0) ushr 24) and 0xFF)
    }

    @Test
    fun q15KeepsTexelEdgesAndCentersAt16k() {
        val atlasSize = 16_384
        val out = IntArray(TriangleRecord.UINTS)
        for (texel in 0..<atlasSize) {
            val edge = texel.toFloat() / atlasSize
            val center = (texel + 0.5f) / atlasSize
            TriangleRecord.write(out, 0, TriangleRecord.LAYER_SOLID,
                edge, center, 0f, 1f, 1f, 0f, 0f, 0f, 1f)
            val uv = TriangleRecord.packedUv(out, 0, 0)
            assertEquals(edge, TriangleRecord.u(uv))
            assertEquals(center, TriangleRecord.v(uv))
        }
        assertFailsWith<IllegalArgumentException> {
            TriangleRecord.write(out, 0, TriangleRecord.LAYER_SOLID,
                -1f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 1f)
        }
    }

    @Test
    fun geometricNormalIsAccurateUnitLengthCrossProduct() {
        val normal = FloatArray(3)
        TriangleRecord.geometricNormal(
            0f, 0f, 0f,
            1f, 0f, 0f,
            0f, 0f, 1f,
            normal,
        )
        assertEquals(0f, normal[0], 1e-6f)
        assertEquals(-1f, normal[1], 1e-6f)
        assertEquals(0f, normal[2], 1e-6f)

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
}

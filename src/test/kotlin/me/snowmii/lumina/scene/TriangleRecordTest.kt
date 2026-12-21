package me.snowmii.lumina.scene

import me.snowmii.lumina.scene.TriangleRecord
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
        )
        assertEquals(1f, TriangleRecord.u(TriangleRecord.packedUv(out, 0, 1)))
        assertEquals(1f, TriangleRecord.v(TriangleRecord.packedUv(out, 0, 2)))
        val flags = TriangleRecord.flags(out, 0)
        assertEquals(TriangleRecord.LAYER_CUTOUT, flags and TriangleRecord.LAYER_MASK)
        assertEquals(-2.5f, TriangleRecord.emission(out, 0))
        for ((channel, expected) in listOf(0.2f, 0.4f, 0.6f).withIndex()) {
            val actual = ((TriangleRecord.tint(out, 0) ushr (channel * 8)) and 0xFF) / 255f
            assertEquals(expected, actual, 1f / 255f)
        }
        assertEquals(0, flags and TriangleRecord.FLAG_TANGENT)
        assertEquals(0, flags and TriangleRecord.FLAG_LEFT_HANDED)
    }

    @Test
    fun thicknessDoesNotOverlapReliefModeAndLayerMasksAreDisjoint() {
        assertEquals(0, TriangleRecord.SOLID_FACE_FLAGS_MASK and TriangleRecord.FLAG_GLASS_SEAM)
        assertEquals(0, TriangleRecord.SOLID_FACE_FLAGS_MASK and TriangleRecord.FLAG_WATER)
        assertEquals(0, TriangleRecord.THICKNESS_MASK and TriangleRecord.RELIEF_MODE_MASK)
        assertEquals(0, TriangleRecord.THICKNESS_MASK and TriangleRecord.FLAG_GLASS_SEAM)
        assertEquals(0, TriangleRecord.THICKNESS_MASK and TriangleRecord.FLAG_WATER)
        val out = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(
            out, 0, TriangleRecord.LAYER_TRANSLUCENT,
            0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 1f,
            faceFlags = TriangleRecord.FLAG_GLASS_SEAM or (14 shl TriangleRecord.THICKNESS_SHIFT),
            lightLevel = TriangleRecord.packLightLevel(9, 13),
        )
        assertEquals(14, TriangleRecord.thickness(TriangleRecord.flags(out, 0)))
        assertEquals(TriangleRecord.RELIEF_MODE_NONE, TriangleRecord.reliefMode(TriangleRecord.flags(out, 0)))
        assertEquals(TriangleRecord.packLightLevel(9, 13), (TriangleRecord.tint(out, 0) ushr 24) and 0xFF)

        TriangleRecord.write(
            out, 0, TriangleRecord.LAYER_TRANSLUCENT,
            0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 1f,
            thin = true,
        )
        val thinIgnoredFlags = TriangleRecord.flags(out, 0)
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, thinIgnoredFlags and TriangleRecord.LAYER_MASK)
        assertEquals(0, thinIgnoredFlags and TriangleRecord.FLAG_THIN)
        assertEquals(0, TriangleRecord.thickness(thinIgnoredFlags))

        TriangleRecord.write(
            out, 0, TriangleRecord.LAYER_TRANSLUCENT,
            0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 1f,
            faceFlags = 1 shl TriangleRecord.THICKNESS_SHIFT,
        )
        val paneFlags = TriangleRecord.flags(out, 0)
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, paneFlags and TriangleRecord.LAYER_MASK)
        assertEquals(1, TriangleRecord.thickness(paneFlags))
        assertTrue((paneFlags and TriangleRecord.LAYER_MASK) != TriangleRecord.LAYER_SOLID)
        assertTrue((paneFlags and TriangleRecord.LAYER_MASK) != TriangleRecord.LAYER_CUTOUT)
        assertFailsWith<IllegalArgumentException> {
            TriangleRecord.write(
                out, 0, TriangleRecord.LAYER_SOLID,
                0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 1f,
                faceFlags = TriangleRecord.FLAG_GLASS_SEAM,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            TriangleRecord.write(
                out, 0, TriangleRecord.LAYER_CUTOUT,
                0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 1f,
                faceFlags = 2 shl TriangleRecord.THICKNESS_SHIFT,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            TriangleRecord.write(
                out, 0, TriangleRecord.LAYER_TRANSLUCENT,
                0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 1f,
                faceFlags = TriangleRecord.RELIEF_MODE_SHARP shl TriangleRecord.RELIEF_MODE_SHIFT,
            )
        }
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

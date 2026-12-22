package me.snowmii.lumina.scene

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TriangleRecordTest {
    @Test
    fun recordIs32BytesAndPreservesLayerFlagsAndLightLevel() {
        assertEquals(32, TriangleRecord.BYTES)
        assertEquals(8, TriangleRecord.INTS)
        val out = IntArray(TriangleRecord.INTS)
        TriangleRecord.write(
            out, 0, TriangleRecord.LAYER_SOLID,
            0f, 0f, 1f, 0f, 1f, 1f,
            0f, 1f, 0f,
            emissionLevel = 4.5f, tintR = 0.5f, tintG = 0.25f, tintB = 1f,
            thin = true, faceFlags = TriangleRecord.FLAG_SUBMERGED, rainReach = 3, lightLevel = 0xB7,
        )
        val flags = TriangleRecord.flags(out, 0)
        assertEquals(TriangleRecord.LAYER_SOLID, flags and TriangleRecord.LAYER_MASK)
        assertTrue(flags and TriangleRecord.FLAG_THIN != 0)
        assertTrue(flags and TriangleRecord.FLAG_SUBMERGED != 0)
        assertEquals(3, flags ushr TriangleRecord.RAIN_SHIFT)
        assertEquals(0xB7, TriangleRecord.tint(out, 0) ushr 24)
        assertEquals(4.5f, TriangleRecord.emission(out, 0), 0.01f)
    }

    @Test
    fun translucentNeverSetsThinFlagAndSupportsThickness() {
        val out = IntArray(TriangleRecord.INTS)
        TriangleRecord.write(
            out, 0, TriangleRecord.LAYER_TRANSLUCENT,
            0f, 0f, 1f, 0f, 1f, 1f,
            0f, 0f, 1f,
            thin = true,
            faceFlags = TriangleRecord.FLAG_GLASS_SEAM or (TriangleRecord.THICKNESS_PANE shl TriangleRecord.THICKNESS_SHIFT),
        )
        val flags = TriangleRecord.flags(out, 0)
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, flags and TriangleRecord.LAYER_MASK)
        assertTrue(flags and TriangleRecord.FLAG_GLASS_SEAM != 0)
        assertEquals(TriangleRecord.THICKNESS_PANE, (flags and TriangleRecord.THICKNESS_MASK) ushr TriangleRecord.THICKNESS_SHIFT)
        TriangleRecord.write(out, 0, TriangleRecord.LAYER_TRANSLUCENT, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 1f, thin = true)
        assertEquals(0, TriangleRecord.flags(out, 0) and TriangleRecord.FLAG_THIN)
    }

    @Test
    fun rejectsIncompatibleLayerFlagsAndDecodesSharedSecondUvXor() {
        val out = IntArray(TriangleRecord.INTS)
        assertFailsWith<IllegalArgumentException> {
            TriangleRecord.write(out, 0, TriangleRecord.LAYER_SOLID, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f, 0f, faceFlags = TriangleRecord.FLAG_WATER)
        }
        TriangleRecord.write(out, 0, TriangleRecord.LAYER_SOLID, 0f, 0f, 0.5f, 0f, 0.5f, 0.5f, 0f, 1f, 0f)
        val uv3 = TriangleRecord.packedUv(out, 0, 1, sharedSecond = true)
        assertEquals(0f, TriangleRecord.u(uv3), 1e-4f)
        assertEquals(0.5f, TriangleRecord.v(uv3), 1e-4f)
    }
}

package me.snowmii.lumina

import org.joml.Vector3f

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmissionAndNormalFallbackTest {

    private data class EmissionCase(
        val name: String,
        val packedLight: Int,
        val emission: Int,
        val expectedSky: Int,
        val expectedBlock: Int,
        val expectedEmission: Int,
    )

    @Test
    fun emissionPackingCases() {
        val cases = listOf(
            EmissionCase("neighbor sky14 block6 emission0", (14 shl 20) or (6 shl 4), 0, 14, 6, 0),
            EmissionCase("lantern sky0 block15 emission15", (0 shl 20) or (15 shl 4), 15, 0, 15, 15),
            EmissionCase("emissive quad override sky12 block3", (12 shl 20) or (3 shl 4), maxOf(0, 15), 12, 3, 15),
            EmissionCase("stale nibble cleared to 0", (10 shl 20) or (5 shl 4) or 0xB, 0, 10, 5, 0),
            EmissionCase("stale nibble replaced by 15", (10 shl 20) or (5 shl 4) or 0xB, 15, 10, 5, 15),
            EmissionCase("out-of-range negative clamped to 0", (8 shl 20) or (4 shl 4), -5, 8, 4, 0),
            EmissionCase("out-of-range above 15 clamped to 15", (8 shl 20) or (4 shl 4), 25, 8, 4, 15),
        )
        for (c in cases) {
            val result = LuminaRenderState.packEmission(c.packedLight, c.emission)
            assertEquals(c.expectedSky, (result ushr 20) and 0xF, "${c.name}: sky bits")
            assertEquals(c.expectedBlock, (result ushr 4) and 0xF, "${c.name}: block bits")
            assertEquals(c.expectedEmission, result and 0xF, "${c.name}: emission nibble")
        }
    }

    private fun unpackNormal(rawX: Int, rawY: Int): Vector3f {
        if (rawX == 0 || rawY == 0) return Vector3f(0f)
        val px = (rawX - 1) / 254.0f * 2.0f - 1.0f
        val py = (rawY - 1) / 254.0f * 2.0f - 1.0f
        var vz = 1.0f - Math.abs(px) - Math.abs(py)
        var vx = px
        var vy = py
        if (vz < 0.0f) {
            val sx = if (vx >= 0.0f) 1.0f else -1.0f
            val sy = if (vy >= 0.0f) 1.0f else -1.0f
            vx = (1.0f - Math.abs(py)) * sx
            vy = (1.0f - Math.abs(px)) * sy
        }
        val len = Math.sqrt((vx * vx + vy * vy + vz * vz).toDouble()).toFloat()
        return Vector3f(vx / len, vy / len, vz / len)
    }

    @Test
    fun octahedralNormalCardinalDirectionsExact() {
        val cardinals = listOf(
            "UP" to Vector3f(0f, 1f, 0f),
            "DOWN" to Vector3f(0f, -1f, 0f),
            "NORTH" to Vector3f(0f, 0f, -1f),
            "SOUTH" to Vector3f(0f, 0f, 1f),
            "WEST" to Vector3f(-1f, 0f, 0f),
            "EAST" to Vector3f(1f, 0f, 0f),
        )

        for ((name, expected) in cardinals) {
            val packed = LuminaRenderState.packNormalOct(expected.x, expected.y, expected.z)
            assertTrue(packed != 0, "$name: packed normal must be non-zero")
            val rawX = packed and 0xFF
            val rawY = (packed ushr 8) and 0xFF
            val decoded = unpackNormal(rawX, rawY)
            assertEquals(expected.x, decoded.x, 1e-5f, "$name: X component mismatch")
            assertEquals(expected.y, decoded.y, 1e-5f, "$name: Y component mismatch")
            assertEquals(expected.z, decoded.z, 1e-5f, "$name: Z component mismatch")
        }
    }

    @Test
    fun octahedralNormalDiagonalQuadsAccurate() {
        val diag = Vector3f(0.707106f, 0f, 0.707106f)
        val packed = LuminaRenderState.packNormalOct(diag.x, diag.y, diag.z)
        val decoded = unpackNormal(packed and 0xFF, (packed ushr 8) and 0xFF)
        val dot = diag.dot(decoded)
        assertTrue(dot > 0.999f, "Diagonal normal cosine similarity must exceed 0.999, got $dot")
    }

    @Test
    fun packEmissionAndNormalPreservesAllFields() {
        val packedLight = (14 shl 20) or (6 shl 4)
        val emission = 11
        val normal = Vector3f(0f, 1f, 0f)

        val result = LuminaRenderState.packEmissionAndNormal(packedLight, emission, normal.x, normal.y, normal.z)

        // Vanilla sky light (bits 20..23) and block light (bits 4..7)
        assertEquals(14, (result ushr 20) and 0xF, "Sky light preserved")
        assertEquals(6, (result ushr 4) and 0xF, "Block light preserved")
        assertEquals(11, result and 0xF, "Emission preserved")

        // Unpack UV2.x (low short) and UV2.y (high short) as in shader
        val uv2X = result and 0xFFFF
        val uv2Y = (result ushr 16) and 0xFFFF

        assertEquals(11, uv2X and 0xF, "Shader emission unpack")
        assertEquals(6, (uv2X and 0xF0) ushr 4, "Shader block light unpack")
        assertEquals(14, (uv2Y and 0xF0) ushr 4, "Shader sky light unpack")

        val rawX = (uv2X ushr 8) and 0xFF
        val rawY = (uv2Y ushr 8) and 0xFF
        val decoded = unpackNormal(rawX, rawY)
        assertEquals(0f, decoded.x, 1e-5f)
        assertEquals(1f, decoded.y, 1e-5f)
        assertEquals(0f, decoded.z, 1e-5f)
    }
}

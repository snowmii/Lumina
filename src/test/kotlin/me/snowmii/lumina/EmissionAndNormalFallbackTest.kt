package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertEquals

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
}

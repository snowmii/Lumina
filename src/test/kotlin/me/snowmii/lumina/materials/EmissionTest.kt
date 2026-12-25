package me.snowmii.lumina.materials

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Blocks
import kotlin.math.PI
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmissionTest {
    private companion object {
        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        const val NEIGHBOUR_CENTRE_DISTANCE = 0.5
        const val WHITE = -0x1
        const val BLACK = -0x1000000
        const val PURE_BLUE = -0xFFFF01
        const val CLEAR = 0xFFFFFF
        val WHOLE_ATLAS = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val STONE = Blocks.STONE.defaultBlockState()
        val GLOWSTONE = Blocks.GLOWSTONE.defaultBlockState()
        val TORCH = Blocks.TORCH.defaultBlockState()
    }

    @Test
    fun vertexLightPackAndUnpackRoundTripLowFourBitsAndPreserveRest() {
        val base = 0x00F0_00A0
        for (level in 0..Emission.MAX_BLOCK_LIGHT) {
            val packed = Emission.packVertexLight(base, level)
            assertEquals(base and Emission.VERTEX_LIGHT_MASK.inv(), packed and Emission.VERTEX_LIGHT_MASK.inv())
            assertEquals(level, Emission.unpackVertexLight(packed.toShort()))
        }
        assertEquals(Emission.MAX_BLOCK_LIGHT, Emission.unpackVertexLight(Emission.packVertexLight(base, 99).toShort()))
        assertEquals(0, Emission.unpackVertexLight(Emission.packVertexLight(base, -5).toShort()))
    }

    @Test
    fun shaderAtlasByteContractMatchesKotlin() {
        val glsl = checkNotNull(javaClass.getResource("/assets/lumina/shaders/include/scene/material_atlas.glsl")).readText()
        fun constant(name: String) = Regex("\\b$name = ([0-9.]+)").find(glsl)!!.groupValues[1].toFloat()
        assertEquals(EMISSION_AUTHORED_MAX.toFloat(), constant("EMISSION_AUTHORED_MAX"))
        assertEquals(EMISSION_UNMAPPED.toFloat(), constant("EMISSION_UNMAPPED"))
    }

    @Test
    fun texelsLitOnlyInLaterFramesStillGlow() {
        val glow = glowAcrossFrames(intArrayOf(WHITE, BLACK, WHITE, WHITE), floatArrayOf(0f, 1f, 1f, 0f), 1, 4, 1, 1)
        assertEquals(0.25f, java.lang.Float.float16ToFloat(glow.single()), 1e-3f)
    }

    @Test
    fun fullLevelFaceLightsTheNeighbourCentreToPaperWhite() {
        val steps = 400
        var irradiance = 0.0
        for (j in 0..<steps) for (i in 0..<steps) {
            val x = (i + 0.5) / steps - 0.5
            val y = (j + 0.5) / steps - 0.5
            val d2 = x * x + y * y + NEIGHBOUR_CENTRE_DISTANCE * NEIGHBOUR_CENTRE_DISTANCE
            irradiance += NEIGHBOUR_CENTRE_DISTANCE * NEIGHBOUR_CENTRE_DISTANCE / (d2 * d2) / (steps * steps)
        }
        val whiteSurface = Emission.FULL_LEVEL_FACE_RADIANCE * irradiance / PI
        assertEquals(1.0, whiteSurface, 1e-3)
    }

    @Test
    fun powerLawAreaScalingInterpolatesConstantRadianceAndConstantFlux() {
        fun faceRadiantFlux(vararg texels: Int, level: Int, exponent: Float = Emission.DEFAULT_AREA_SCALING): Float {
            Emission.setAtlas(EmissionTexels(texels.size, 1).apply {
                texels.forEachIndexed { x, argb ->
                    emission[x, 0] = ATLAS_EMISSION_MASKED or ATLAS_EMISSION_LIT
                    glow[x, 0] = glowTexel(argb, 1f)
                }
            })
            try {
                val meanGlow = Emission.meanQuadGlow(WHOLE_ATLAS)
                return Emission.normalizedRadiance(level, meanGlow, exponent) * meanGlow
            } finally {
                Emission.clearAtlas()
            }
        }
        val l15 = Emission.FULL_LEVEL_FACE_RADIANCE
        assertEquals(l15, faceRadiantFlux(WHITE, WHITE, level = 15, exponent = 1f), l15 * 1e-3f)
        assertEquals(l15, faceRadiantFlux(WHITE, BLACK, level = 15, exponent = 1f), l15 * 1e-3f)
        assertEquals(l15, faceRadiantFlux(WHITE, CLEAR, level = 15, exponent = 1f), l15 * 1e-3f)
        assertEquals(l15 * 49f / 225f, faceRadiantFlux(WHITE, BLACK, level = 7, exponent = 1f), l15 * 1e-3f)

        assertEquals(l15 * 0.5f, faceRadiantFlux(WHITE, BLACK, level = 15, exponent = 0f), l15 * 1e-3f)
        val halfFaceDefault = faceRadiantFlux(WHITE, BLACK, level = 15)
        assertEquals(l15 * 0.5f.pow(1f - Emission.DEFAULT_AREA_SCALING), halfFaceDefault, l15 * 1e-3f)
    }

    @Test
    fun saturatedColorNormalizesByPeakChannelWithoutBoostingSingleChannel() {
        Emission.setAtlas(EmissionTexels(1, 1).apply {
            emission[0, 0] = ATLAS_EMISSION_MASKED or ATLAS_EMISSION_LIT
            glow[0, 0] = glowTexel(PURE_BLUE, 1f)
        })
        try {
            val scale = Emission.terrainQuadRadiance(WHOLE_ATLAS, glow = 15, GLOWSTONE)
            assertEquals(Emission.FULL_LEVEL_FACE_RADIANCE, scale, Emission.FULL_LEVEL_FACE_RADIANCE * 1e-2f)
        } finally {
            Emission.clearAtlas()
        }
    }

    @Test
    fun authoredPbrScalesWithAreaOnLitBlocksAndStaysUnscaledWhenDecorative() {
        Emission.setAtlas(EmissionTexels(2, 1).apply {
            emission[0, 0] = ATLAS_EMISSION_MASKED or ATLAS_EMISSION_AUTHORED or ATLAS_EMISSION_LIT
            glow[0, 0] = glowTexel(WHITE, 0.5f)
            emission[1, 0] = ATLAS_EMISSION_MASKED or ATLAS_EMISSION_AUTHORED
            glow[1, 0] = 0
        })
        try {
            assertEquals(Emission.FULLY_LIT_RADIANCE, Emission.terrainQuadRadiance(WHOLE_ATLAS, glow = 0, STONE))
            val litScale = Emission.terrainQuadRadiance(WHOLE_ATLAS, glow = 14, TORCH)
            val expected = Emission.normalizedRadiance(14, 0.25f)
            assertEquals(expected, litScale, expected * 1e-2f)
        } finally {
            Emission.clearAtlas()
        }
    }

    @Test
    fun whatGlowsWithoutABlockLightLevelIsDiffuseWhateverItsSize() {
        val flower = Blocks.OPEN_EYEBLOSSOM.defaultBlockState()
        assertEquals(0, flower.lightEmission)
        for (texels in listOf(listOf(WHITE, WHITE), listOf(WHITE, BLACK))) {
            Emission.setAtlas(EmissionTexels(2, 1).apply {
                texels.forEachIndexed { x, argb ->
                    emission[x, 0] = ATLAS_EMISSION_MASKED or ATLAS_EMISSION_LIT
                    glow[x, 0] = glowTexel(argb, 1f)
                }
            })
            try {
                assertEquals(Emission.FULLY_LIT_RADIANCE, Emission.terrainQuadRadiance(WHOLE_ATLAS, glow = 15, flower))
            } finally {
                Emission.clearAtlas()
            }
        }
        assertEquals(Emission.FULLY_LIT_RADIANCE / 3f, Emission.diffuseGlow(5), 1e-6f)
    }

    @Test
    fun aGlowTheModelMarksIsNotWeakenedByTheBlocksOwnFaintLight() {
        val bush = Blocks.FIREFLY_BUSH.defaultBlockState()
        assertTrue(bush.lightEmission in 1..<Emission.MAX_BLOCK_LIGHT)
        assertEquals(Emission.FULLY_LIT_RADIANCE, Emission.terrainQuadRadiance(WHOLE_ATLAS, glow = 15, bush))
    }

    @Test
    fun smallModelAndOneSidedModelMatchReferenceCubePerDirection() {
        val fullCube = ProjectedRadiantFlux().apply { addUnitCube(1f) }
        val oneSided = ProjectedRadiantFlux().apply {
            addQuad(floatArrayOf(0f, 0f, 1f, 1f, 0f, 1f, 1f, 1f, 1f, 0f, 1f, 1f), 1f)
        }
        assertEquals(fullCube.peak(), oneSided.peak(), 1e-5f)

        val torchSideArea = (2f / 16f) * (10f / 16f)
        val torch = ProjectedRadiantFlux().apply {
            val x0 = 7f / 16f; val x1 = 9f / 16f; val y0 = 0f; val y1 = 10f / 16f; val z0 = 7f / 16f; val z1 = 9f / 16f
            addQuad(floatArrayOf(x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1), 1f)
            addQuad(floatArrayOf(x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0), 1f)
            addQuad(floatArrayOf(x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1), 1f)
            addQuad(floatArrayOf(x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0), 1f)
            addQuad(floatArrayOf(x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0), 1f)
        }
        assertEquals(torchSideArea, torch.peak(), 1e-5f)

        val torchConstantFlux = Emission.normalizedRadiance(14, torch.peak(), areaExponent = 1f) * torchSideArea
        val cryingConstantFlux = Emission.normalizedRadiance(10, fullCube.peak(), areaExponent = 1f) * 1f
        assertEquals((14f * 14f) / (10f * 10f), torchConstantFlux / cryingConstantFlux, 1e-3f)

        val torchDefaultRad = Emission.normalizedRadiance(14, torch.peak())
        val torchConstantFluxRad = Emission.normalizedRadiance(14, torch.peak(), areaExponent = 1f)
        assertEquals(true, torchDefaultRad > Emission.levelFaceRadiance(14) && torchDefaultRad < torchConstantFluxRad)
    }
}

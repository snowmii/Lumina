package me.snowmii.lumina.material

import me.snowmii.lumina.engine.material.CanonicalMaterialSample
import me.snowmii.lumina.engine.material.LabPbr13Adapter
import me.snowmii.lumina.engine.material.LabPbr13Sample
import me.snowmii.lumina.engine.material.MaterialMip
import me.snowmii.lumina.engine.material.Rgb
import me.snowmii.lumina.engine.material.Rgba8
import me.snowmii.lumina.engine.material.materialMipPixel
import me.snowmii.lumina.engine.material.mergePackedProperties
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LabPbr13AdapterTest {
    private val white = Rgb(1f, 1f, 1f)

    @Test
    fun missingMapsStayUnmaterialled() {
        val material = translate(white, null, null)
        assertEquals(CanonicalMaterialSample.UNMATERIALLED.copy(porosity = LabPbr13Adapter.DEFAULT_POROSITY), material)
        assertEquals(1f, material.transmissionWeight)
        assertEquals(1.5f, material.ior)
        assertEquals(1f, material.height)
    }

    @Test
    fun normalMapRemainsAvailableWithoutSpecularMap() {
        val material = translate(white, Rgba8(128, 128, 255, 255), null)

        assertTrue(material.normalAvailable)
    }

    @Test
    fun decodesRequiredLabPbrChannels() {
        val material = translate(
            white,
            Rgba8(255, 0, 64, 128),
            Rgba8(128, 51, 0, 127),
        )

        assertTrue(material.normalAvailable)
        assertTrue(material.tangentNormal.r > 0f)
        assertTrue(material.tangentNormal.g > 0f)
        assertEquals(1f, length(material.tangentNormal), 1e-5f)
        assertEquals(64f / 255f, material.ambientOcclusion, 1e-6f)
        assertEquals(128f / 255f, material.height, 1e-6f)
        assertEquals((1f - 128f / 255f) * (1f - 128f / 255f), material.linearRoughness, 1e-6f)
        assertEquals(51f / 255f, material.specularF0.r, 1e-6f)
        assertEquals(1f, material.diffuseWeight)
        assertEquals(127f / 254f, material.emissionStrength, 1e-6f)
        assertEquals(1f, material.transmissionWeight)
        assertEquals(1.5f, material.ior)
    }

    @Test
    fun spbrMetalAndEmissionSamplesTranslateWithoutVanillaGuesses() {
        val goldBaseLinear = Rgb(0.991f, 0.745f, 0.065f)
        val gold = translate(goldBaseLinear, null, Rgba8(200, 238, 0, 255))
        val glowstone = translate(white, null, Rgba8(128, 0, 0, 213))

        assertEquals(0f, gold.diffuseWeight)
        assertEquals(false, gold.normalAvailable)
        assertEquals(goldBaseLinear, gold.specularF0)
        assertEquals(0f, gold.emissionStrength)
        assertEquals(213f / 254f, glowstone.emissionStrength, 1e-6f)
    }

    @Test
    fun canonicalOpticsUseStablePackedIorDefaults() {
        assertEquals(1f, CanonicalMaterialSample.UNMATERIALLED.transmissionWeight)
        assertEquals(1.5f, CanonicalMaterialSample.UNMATERIALLED.ior)
    }

    @Test
    fun porosityAndSubsurfaceShareBlueByRange() {
        val porous = translate(white, null, Rgba8(0, 10, 32, 255))
        val scattering = translate(white, null, Rgba8(0, 10, 160, 255))
        assertEquals(0.5f, porous.porosity)
        assertEquals(0f, porous.subsurface)
        assertEquals(0f, scattering.porosity)
        assertEquals(95f / 190f, scattering.subsurface)
    }

    @Test
    fun packedPropertiesMergeByKindThenAverageWinners() {
        val porous = 128
        assertEquals(porous or 20, mergePackedProperties(intArrayOf(porous or 10, porous or 30, 63, porous or 20)))
        assertEquals(64 or 63, mergePackedProperties(intArrayOf(64 or 63, 64 or 63, 0, porous)))
    }

    @Test
    fun materialMipsAverageDataWithoutSrgbOrAlphaCutoutRules() {
        val linear = materialMipPixel(
            intArrayOf(argb(0, 0, 0, 0), argb(255, 255, 255, 255), argb(0, 0, 0, 0), argb(255, 255, 255, 255)),
            MaterialMip.LINEAR,
        )
        val normal = materialMipPixel(
            intArrayOf(
                argb(64, 255, 128, 255),
                argb(192, 0, 128, 255),
                argb(64, 128, 255, 255),
                argb(192, 128, 0, 255)
            ),
            MaterialMip.NORMAL_AO,
        )

        assertEquals(argb(0, 180, 128, 0), linear)
        assertEquals(128, normal ushr 24)
        assertEquals(255, normal and 255)
    }

    @Test
    fun predefinedMetalsUseLabPbrOpticalConstants() {
        val gold = translate(white, null, Rgba8(255, 231, 0, 255))

        assertEquals(0f, gold.diffuseWeight)
        assertTrue(gold.specularF0.r > gold.specularF0.g)
        assertTrue(gold.specularF0.g > gold.specularF0.b)
    }

    @Test
    fun heightSurvivesWithoutSpecularAndDoesNotAffectNormalMips() {
        val low = translate(white, Rgba8(128, 128, 64, 0), null)
        val high = translate(white, Rgba8(128, 128, 64, 255), null)
        assertEquals(0f, low.height)
        assertEquals(1f, high.height)
        assertEquals(low.tangentNormal, high.tangentNormal)
        assertEquals(low.ambientOcclusion, high.ambientOcclusion)
        val mip = materialMipPixel(
            intArrayOf(argb(64, 128, 128, 0), argb(192, 128, 128, 255)),
            MaterialMip.NORMAL_AO,
        )
        assertEquals(argb(128, 128, 128, 128), mip)
    }

    @Test
    fun decodesSubsurfaceScatteringFromSpecularBlue() {
        // LabPBR 1.3: channel B < 65 is 0.0 (subsurface disabled)
        val sss0 = translate(white, null, Rgba8(128, 51, 0, 255))
        val sss64 = translate(white, null, Rgba8(128, 51, 64, 255))
        val sss65 = translate(white, null, Rgba8(128, 51, 65, 255))
        val sss160 = translate(white, null, Rgba8(128, 51, 160, 255))
        val sss255 = translate(white, null, Rgba8(128, 51, 255, 255))

        assertEquals(0f, sss0.subsurface)
        assertEquals(0f, sss64.subsurface)
        assertEquals(0f, sss65.subsurface)
        assertEquals(0.5f, sss160.subsurface, 1e-4f)
        assertEquals(1f, sss255.subsurface, 1e-4f)

        // Metals (G >= 230) never have SSS even if channel B is non-zero
        val metallicWithB = translate(white, null, Rgba8(128, 235, 255, 255))
        assertEquals(0f, metallicWithB.subsurface)
    }

    @Test
    fun foliageSpriteClassifierMatchesThinPlantsAndRejectsSolidsAndDoors() {
        val leaves = net.minecraft.resources.Identifier.parse("minecraft:block/oak_leaves")
        val grass = net.minecraft.resources.Identifier.parse("minecraft:block/short_grass")
        val tallGrass = net.minecraft.resources.Identifier.parse("minecraft:block/tall_grass_top")
        val fern = net.minecraft.resources.Identifier.parse("minecraft:block/fern")
        val dandelion = net.minecraft.resources.Identifier.parse("minecraft:block/dandelion")

        val grassBlockTop = net.minecraft.resources.Identifier.parse("minecraft:block/grass_block_top")
        val grassBlockSide = net.minecraft.resources.Identifier.parse("minecraft:block/grass_block_side")
        val door = net.minecraft.resources.Identifier.parse("minecraft:block/oak_door_top")
        val trapdoor = net.minecraft.resources.Identifier.parse("minecraft:block/oak_trapdoor")
        val ladder = net.minecraft.resources.Identifier.parse("minecraft:block/ladder")
        val bars = net.minecraft.resources.Identifier.parse("minecraft:block/iron_bars")
        val stone = net.minecraft.resources.Identifier.parse("minecraft:block/stone")

        assertTrue(0f < me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(leaves))
        assertTrue(0f < me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(grass))
        assertTrue(0f < me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(tallGrass))
        assertTrue(0f < me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(fern))
        assertTrue(0f < me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(dandelion))

        assertEquals(0f, me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(grassBlockTop))
        assertEquals(0f, me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(grassBlockSide))
        assertEquals(0f, me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(door))
        assertEquals(0f, me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(trapdoor))
        assertEquals(0f, me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(ladder))
        assertEquals(0f, me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(bars))
        assertEquals(0f, me.snowmii.lumina.engine.material.PbrMaterialAtlases.defaultSubsurface(stone))

        fun subsurfaceOf(path: String) = me.snowmii.lumina.engine.material.PbrMaterialAtlases
            .defaultSubsurface(net.minecraft.resources.Identifier.parse("minecraft:block/$path"))
        assertEquals(0.40f, subsurfaceOf("brain_coral_fan"))
        assertEquals(0f, subsurfaceOf("dead_brain_coral_fan"))
        assertEquals(0.6f, subsurfaceOf("snow"))
        assertEquals(0.3f, subsurfaceOf("white_wool"))
    }

    private fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b

    private fun translate(baseColor: Rgb, normal: Rgba8?, specular: Rgba8?) =
        LabPbr13Adapter.translate(LabPbr13Sample(baseColor, normal, specular))

    private fun length(value: Rgb) = sqrt(value.r * value.r + value.g * value.g + value.b * value.b)
}

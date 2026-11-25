package me.snowmii.lumina.engine.material

import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals

class MaterialTranslationTest {
    private fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b

    @Test
    fun metalCodesMergeByMajorityNotAverage() {
        assertEquals(10, mergeMetalCodes(intArrayOf(231, 10, 10, 10)))
        assertEquals(25, mergeMetalCodes(intArrayOf(10, 20, 30, 40)))
        assertEquals(10, mergeMetalCodes(intArrayOf(10, 231, 231, 10)))
    }

    @Test
    fun linearMipKeepsMetalCodeAsLookupKey() {
        val mip = materialMipPixel(
            intArrayOf(argb(0, 0, 0, 231), argb(0, 0, 0, 10), argb(0, 0, 0, 10), argb(0, 0, 0, 10)),
            MaterialMip.LINEAR,
        )
        assertEquals(10, mip and 255)
    }

    @Test
    fun companionSpecularDownsampleMergesMetalCodeAndAveragesOtherChannels() {
        val pixel = downsampleSpecularPixel(
            intArrayOf(argb(255, 200, 231, 0), argb(255, 200, 10, 0), argb(255, 200, 10, 0), argb(255, 200, 10, 0)),
        )
        assertEquals(200, pixel shr 16 and 255)
        assertEquals(10, pixel shr 8 and 255)
        assertEquals(255, pixel ushr 24)
    }

    @Test
    fun atlasEncodingPreservesAllLabPbrRoughnessBytes() {
        for (red in 0..255) {
            val source = LabPbr13Sample(Rgb(1f, 1f, 1f), null, Rgba8(red, 10, 0, 255))
            val material = LabPbr13Adapter.translate(source)
            val atlasPixel = PbrMaterialAtlases.materialPixel(material, 10, false)
            assertEquals(255 - red, atlasPixel ushr 16 and 255, "LabPBR red $red")
        }
    }

    @Test
    fun companionResizeAndAtlasMipsAverageTheSameLinearRoughness() {
        val mirror = argb(255, 255, 10, 0)
        val rough = argb(255, 0, 10, 0)
        val fitted = downsampleSpecularPixel(intArrayOf(mirror, rough, mirror, rough))
        val mip = materialMipPixel(intArrayOf(0, 255 shl 16, 0, 255 shl 16), MaterialMip.LINEAR)
        assertEquals(180, mip ushr 16 and 255)
        assertEquals(180, 255 - (fitted ushr 16 and 255))
    }

    @Test
    fun filteringRetainsNonzeroRoughnessNearAMirror() {
        val pixels = IntArray(9)
        pixels[0] = 1 shl 16
        assertEquals(1, materialMipPixel(pixels, MaterialMip.LINEAR) ushr 16 and 255)
        assertEquals(0, materialMipPixel(IntArray(4), MaterialMip.LINEAR) ushr 16 and 255)
    }

    @Test
    fun companionResizeFiltersBlueWithinTheMajorityPropertyKind() {
        val porous = argb(255, 128, 10, 64)
        val scattering = argb(255, 128, 10, 255)
        val weakScattering = argb(255, 128, 10, 65)
        assertEquals(64, downsampleSpecularPixel(intArrayOf(porous, scattering)) and 255)
        assertEquals(160, downsampleSpecularPixel(intArrayOf(porous, weakScattering, scattering)) and 255)
    }

    @Test
    fun alphaZeroTexelsTakeNeutralValuesFromVisibleTexels() {
        val base = intArrayOf(0xFF000000.toInt(), 0xFF000000.toInt(), 0, 0)
        val normal = intArrayOf(argb(200, 90, 90, 100), argb(200, 90, 90, 100), argb(255, 255, 255, 255), argb(255, 255, 255, 255))
        val material = intArrayOf(argb(3, 40, 0, 10), argb(3, 40, 0, 10), argb(255, 255, 255, 255), argb(255, 255, 255, 255))
        neutralizeTransparentTexels(normal, material, base)
        assertEquals(argb(200, 90, 90, 100), normal[0])
        assertEquals(argb(3, 40, 0, 10), material[0])
        assertEquals(argb(200, 128, 128, 100), normal[2])
        assertEquals(argb(3, 40, 0, 10), material[2])
        assertEquals(argb(3, 40, 0, 10), material[3])
    }

    @Test
    fun unmappedSpriteGlowsFullOnVisibleTexels() {
        assertEquals(argb(3, 40, 255, 10), unmappedEmissionPixel(argb(3, 40, 0, 10)))
        assertEquals(255, unmappedEmissionPixel(argb(0, 0, 0, 0)) shr 8 and 255)
    }

    @Test
    fun spriteWithoutVisibleTexelsIsLeftAlone() {
        val normal = intArrayOf(argb(255, 255, 255, 255))
        val material = intArrayOf(argb(255, 255, 255, 255))
        neutralizeTransparentTexels(normal, material, intArrayOf(0))
        assertEquals(argb(255, 255, 255, 255), material[0])
    }

    @Test
    fun unmaterialledDefaultIsDielectricCodeTen() {
        assertEquals(10, (CanonicalMaterialSample.UNMATERIALLED.specularF0.r * 255f).roundToInt())
        val sample = LabPbr13Adapter.translate(LabPbr13Sample(Rgb(1f, 1f, 1f), null, null))
        val atlasPixel = unmappedEmissionPixel(PbrMaterialAtlases.materialPixel(sample, 10, false))
        assertEquals(argb(128 or 19, 255, 255, 10), atlasPixel)
    }

    @Test
    fun companionSpecularDownsampleDecodesLabPbrEmissionAlphaBeforeAveraging() {
        val mixedOff = downsampleSpecularPixel(
            intArrayOf(argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(0, 0, 10, 0)),
        )
        assertEquals(255, mixedOff ushr 24)

        val quarterMax = downsampleSpecularPixel(
            intArrayOf(argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(254, 0, 10, 0)),
        )
        assertEquals(64, quarterMax ushr 24)
    }

    @Test
    fun alphaZeroTexelsDoNotInheritEmissionFromVisibleTexels() {
        val base = intArrayOf(0xFF000000.toInt(), 0)
        val normal = intArrayOf(argb(200, 90, 90, 100), argb(255, 255, 255, 255))
        val material = intArrayOf(argb(3, 40, 200, 10), argb(255, 255, 255, 255))
        neutralizeTransparentTexels(normal, material, base)
        assertEquals(200, material[0] shr 8 and 255)
        assertEquals(0, material[1] shr 8 and 255)
    }

    @Test
    fun litCounterpartDiffSeparatesEmissiveTexelsFromUnchangedLeaves() {
        assertEquals("block/cave_vines_plant", unlitCounterpartPath("block/cave_vines_plant_lit"))
        assertEquals("block/furnace_front", unlitCounterpartPath("block/furnace_front_on"))
        assertEquals("block/carved_pumpkin", unlitCounterpartPath("block/jack_o_lantern"))
        assertEquals("block/redstone_torch_off", unlitCounterpartPath("block/redstone_torch"))
        assertEquals(null, unlitCounterpartPath("block/stone"))

        val leaf = argb(255, 60, 120, 40)
        val berry = argb(255, 250, 210, 70)
        val mask = inferDiffEmissionMask(
            intArrayOf(leaf, berry, 0),
            intArrayOf(leaf, 0, 0),
        )!!
        assertEquals(0f, mask[0])
        assertEquals(1f, mask[1])
        assertEquals(0f, mask[2])
    }
}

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
    }
}

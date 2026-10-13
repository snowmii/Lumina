package me.snowmii.lumina.material

import me.snowmii.lumina.engine.material.CanonicalMaterialSample
import me.snowmii.lumina.engine.material.LabPbr13Adapter
import me.snowmii.lumina.engine.material.LabPbr13Sample
import me.snowmii.lumina.engine.material.MaterialMip
import me.snowmii.lumina.engine.material.Rgb
import me.snowmii.lumina.engine.material.Rgba8
import me.snowmii.lumina.engine.material.encodeCanonicalIor
import me.snowmii.lumina.engine.material.materialMipPixel
import me.snowmii.lumina.engine.material.packMaterialIor
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LabPbr13AdapterTest {
    private val white = Rgb(1f, 1f, 1f)

    @Test
    fun missingMapsStayUnmaterialled() {
        val material = translate(white, null, null)
        assertEquals(CanonicalMaterialSample.UNMATERIALLED, material)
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
        assertTrue(material.tangentNormal.g > 0f) // DirectX Y- converted to Lumina +Y.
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
        // Center texels from SPBR-21 gold_block_s (G=238) and glowstone_s (A=213).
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
        assertEquals(0.25f, encodeCanonicalIor(1.5f), 1e-6f)
        assertEquals(32, packMaterialIor(1.5f, false))
        assertEquals(160, packMaterialIor(1.5f, true))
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

        assertEquals(argb(128, 128, 128, 128), linear)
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

    private fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b

    private fun translate(baseColor: Rgb, normal: Rgba8?, specular: Rgba8?) =
        LabPbr13Adapter.translate(LabPbr13Sample(baseColor, normal, specular))

    private fun length(value: Rgb) = sqrt(value.r * value.r + value.g * value.g + value.b * value.b)
}

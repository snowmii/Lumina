package me.snowmii.lumina.materials

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MaterialTranslationTest {
    @Test
    fun labPbrPackingHandlesPorositySubsurfaceAndMetal() {
        val dielectric = LabPbrAdapter.packMaterialArgb(argb(0, 64, 10, 32), hasSpec = true)
        assertEquals(255 - 64, dielectric ushr 16 and 255)
        assertEquals(10, dielectric and 255)
        assertTrue((dielectric ushr 24 and 0xC0) == 0x80)

        val sss = LabPbrAdapter.packMaterialArgb(argb(0, 128, 10, 65), hasSpec = true)
        assertEquals(0, sss ushr 24 and 0xC0)
        assertEquals(0f, LabPbrAdapter.subsurface(false, 65), 1e-5f)
        assertTrue(LabPbrAdapter.subsurface(false, 255) > 0.99f)

        val metal = LabPbrAdapter.packMaterialArgb(argb(0, 32, 230, 180), hasSpec = true)
        assertEquals(230, metal and 255)
        assertTrue((metal ushr 24 and 0xC0) == 0x80)
        assertEquals(0, metal ushr 24 and 0x3F)
    }

    @Test
    fun materialMipResolvesPorosityTieBreakAndUnmappedEmission() {
        val pPorosity = argb(0x80 or 32, 100, 50, 10)
        val pSss = argb(20, 100, 50, 10)
        val mip = materialMipPixel(intArrayOf(pPorosity, pSss), MaterialMips.LINEAR)
        assertEquals(0x80, mip ushr 24 and 0xC0)
        assertEquals(32, mip ushr 24 and 0x3F)

        val unmapped = unmappedEmissionPixel(DEFAULT_MATERIAL)
        val mapped = withEmissionByte(DEFAULT_MATERIAL, 200)
        assertEquals(EMISSION_UNMAPPED, materialMipPixel(intArrayOf(unmapped, unmapped, mapped), MaterialMips.LINEAR) ushr 8 and 255)
        assertEquals(0, materialMipPixel(intArrayOf(unmapped, mapped, mapped), MaterialMips.LINEAR) ushr 8 and 255)
        assertEquals(150, materialMipPixel(intArrayOf(withEmissionByte(DEFAULT_MATERIAL, 100), withEmissionByte(DEFAULT_MATERIAL, 200)), MaterialMips.LINEAR) ushr 8 and 255)
    }

    @Test
    fun normalAoPackingFlipsGreenAndClampsOutsideUnitDisk() {
        val flat = LabPbrAdapter.packNormalAoArgb(argb(200, 128, 128, 255))
        assertEquals(200, flat and 255)
        assertEquals(255, flat ushr 24)
        assertEquals(128, flat ushr 16 and 255)
        assertEquals(127, flat ushr 8 and 255)
        val steep = LabPbrAdapter.packNormalAoArgb(argb(128, 255, 0, 255))
        val nx = (steep ushr 16 and 255) / 127.5f - 1f
        val ny = (steep ushr 8 and 255) / 127.5f - 1f
        assertTrue(nx * nx + ny * ny <= 1.02f)
    }

    @Test
    fun emissionInferenceHighlightsBrightCoreOnEmitterSprite() {
        val argbPixels = IntArray(16) { i ->
            if (i in listOf(5, 6, 9, 10)) argb(255, 255, 220, 120) else argb(255, 40, 35, 30)
        }
        val weights = FloatArray(16)
        inferEmissionWeights(argbPixels, weights)
        assertTrue(weights[5] > 0.8f && weights[6] > 0.8f)
        assertTrue(weights[0] < 0.2f && weights[15] < 0.2f)
    }
}

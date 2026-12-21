package me.snowmii.lumina.materials

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LabPbrAdapterTest {
    @Test
    fun missingMapsProduceDefaultPorosityAndZeroEmission() {
        val mat = LabPbrAdapter.packMaterialArgb(0, hasSpec = false)
        assertEquals(255, mat shr 16 and 255)
        assertEquals(0, mat shr 8 and 255)
        assertEquals(10, mat and 255)
        assertTrue((mat ushr 24 and 128) != 0)
    }

    @Test
    fun packsLabPbrNormalAoHeightAndSpecularChannels() {
        val normalAo = LabPbrAdapter.packNormalAoArgb(argb(128, 255, 0, 64))
        assertTrue((normalAo shr 16 and 255) > 128)
        assertTrue((normalAo shr 8 and 255) > 128)
        assertEquals(64, normalAo ushr 24 and 255)
        assertEquals(128, normalAo and 255)

        val mat = LabPbrAdapter.packMaterialArgb(argb(127, 128, 51, 0), hasSpec = true)
        assertEquals(255 - 128, mat shr 16 and 255)
        assertEquals(51, mat and 255)
        assertEquals(127, mat shr 8 and 255)
    }

    @Test
    fun preservesMetalCodesAndAuthoredEmission() {
        val metal = LabPbrAdapter.packMaterialArgb(argb(255, 200, 238, 0), hasSpec = true)
        val glowing = LabPbrAdapter.packMaterialArgb(argb(213, 128, 0, 0), hasSpec = true)

        assertEquals(238, metal and 255)
        assertEquals(0, metal shr 8 and 255)
        assertEquals(213, glowing shr 8 and 255)
    }

    @Test
    fun porosityAndSubsurfaceShareBlueByRange() {
        val porous = LabPbrAdapter.packMaterialArgb(argb(255, 0, 10, 32), hasSpec = true)
        val scattering = LabPbrAdapter.packMaterialArgb(argb(255, 0, 10, 160), hasSpec = true)
        assertTrue((porous ushr 24 and 128) != 0)
        assertEquals(32, porous ushr 24 and 63)
        assertEquals(0, scattering ushr 24 and 128)
        assertEquals(32, scattering ushr 24 and 63)
    }

    @Test
    fun materialMipsAverageDataWithoutSrgbOrAlphaCutoutRules() {
        val normal = materialMipPixel(
            intArrayOf(
                argb(64, 255, 128, 255),
                argb(192, 0, 128, 255),
                argb(64, 128, 255, 255),
                argb(192, 128, 0, 255),
            ),
            MaterialMips.NORMAL_AO,
        )
        assertEquals(128, normal ushr 24)
        assertEquals(255, normal and 255)
    }

    @Test
    fun heightSurvivesWithoutSpecularAndDoesNotAffectNormalMips() {
        val low = LabPbrAdapter.packNormalAoArgb(argb(0, 128, 128, 64))
        val high = LabPbrAdapter.packNormalAoArgb(argb(255, 128, 128, 64))
        assertEquals(0, low and 255)
        assertEquals(255, high and 255)
        assertEquals(64, low ushr 24)
        val mip = materialMipPixel(
            intArrayOf(argb(64, 128, 128, 0), argb(192, 128, 128, 255)),
            MaterialMips.NORMAL_AO,
        )
        assertEquals(argb(128, 128, 128, 128), mip)
    }

    @Test
    fun decodesSubsurfaceScatteringFromSpecularBlue() {
        assertEquals(0f, LabPbrAdapter.subsurface(false, 0))
        assertEquals(0f, LabPbrAdapter.subsurface(false, 64))
        assertEquals(0f, LabPbrAdapter.subsurface(false, 65))
        assertEquals(0.5f, LabPbrAdapter.subsurface(false, 160), 1e-4f)
        assertEquals(1f, LabPbrAdapter.subsurface(false, 255), 1e-4f)
        assertEquals(0f, LabPbrAdapter.subsurface(true, 255))
    }
}

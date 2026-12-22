package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import kotlin.test.Test
import kotlin.test.assertEquals

class TextureMaterialsTest {
    @Test
    fun packImagesReadTheSameWhetherOrNotTheyWereResized() {
        val smoothMetal = argb(255, 200, 238, 0)
        val slope = argb(64, 90, 160, 200)
        for ((texel, specular, expected) in listOf(
            Triple(smoothMetal, true, LabPbrAdapter.packMaterialArgb(smoothMetal, true)),
            Triple(slope, false, LabPbrAdapter.packNormalAoArgb(slope)),
        )) {
            fun image(value: Int) = NativeImage(1, 1, false).also { it.setPixel(0, 0, value) }
            BlockAtlasIngest.CompanionImage(image(texel), packed = false, specular).use { assertEquals(expected, it[0, 0]) }
            BlockAtlasIngest.CompanionImage(image(expected), packed = true, specular).use { assertEquals(expected, it[0, 0]) }
        }
    }

    @Test
    fun glowingOpacitiesComeFromThePacksOwnList() {
        val shader = """
            // 252 = opaque, 127 = half
            if (alphaByte == 252) return 1.0;
            if (alphaByte == 127) return 0.5;
        """
        assertEquals(setOf(252, 127), PackGlow.parse(shader))
    }
}

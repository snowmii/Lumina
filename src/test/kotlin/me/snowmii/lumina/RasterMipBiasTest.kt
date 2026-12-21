package me.snowmii.lumina

import me.snowmii.lumina.session.rasterMipBias
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RasterMipBiasTest {
    @Test
    fun lowerRenderWidthSharpensMore() {
        val performance = rasterMipBias(true, true, 1280, 2560)
        val quality = rasterMipBias(true, true, 1707, 2560)
        val native = rasterMipBias(true, true, 2560, 2560)
        assertTrue(performance < quality && quality < native && native < 0f)
    }

    @Test
    fun disabledNativeAndInvalidTargetsKeepDefaultMips() {
        assertEquals(0f, rasterMipBias(false, true, 1707, 2560))
        assertEquals(0f, rasterMipBias(true, false, 1707, 2560))
        assertEquals(0f, rasterMipBias(true, true, 3840, 2560))
        assertEquals(0f, rasterMipBias(true, true, 0, 2560))
        assertEquals(0f, rasterMipBias(true, true, 1707, 0))
    }
}

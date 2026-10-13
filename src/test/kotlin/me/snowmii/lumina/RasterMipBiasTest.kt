package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertEquals

class RasterMipBiasTest {
    @Test
    fun qualityAndPerformanceUseActualRasterWidth() {
        assertEquals(-1.5846807f, rasterMipBias(true, true, 1707, 2560), 1e-6f)
        assertEquals(-2f, rasterMipBias(true, true, 1280, 2560))
        assertEquals(-1f, rasterMipBias(true, true, 2560, 2560)) // DLAA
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

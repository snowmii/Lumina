package me.snowmii.lumina.engine.gi

import kotlin.test.Test
import kotlin.test.assertEquals

class HardwareGiverTakerGiLayoutTest {
    @Test
    fun giverTakerLayoutMatchesShaderContract() {
        assertEquals(14, HardwareGiverTakerGiLayout.PRIMARY_OPTICAL_BINDING)
        assertEquals(15, HardwareGiverTakerGiLayout.ACCUMULATION_BINDING)
        assertEquals(16, HardwareGiverTakerGiLayout.GEOMETRIC_NORMAL_BINDING)
        assertEquals(17, HardwareGiverTakerGiLayout.SCENE_COLOR_BINDING)
        assertEquals(18, HardwareGiverTakerGiLayout.SCENE_DEPTH_BINDING)
        assertEquals(setOf(19, 20, 21), HardwareGiverTakerGiLayout.STORAGE_IMAGE_BINDINGS)
        assertEquals(22, HardwareGiverTakerGiLayout.DESCRIPTOR_COUNT)
        assertEquals(setOf(15), HardwareGiverTakerGiLayout.STORAGE_BINDINGS)
        assertEquals(16, HardwareGiverTakerGiLayout.ACCUMULATION_STRIDE_BYTES)
        assertEquals(16L * 100L * 100L, HardwareGiverTakerGiLayout.accumulationBytes(100, 100))
    }
}

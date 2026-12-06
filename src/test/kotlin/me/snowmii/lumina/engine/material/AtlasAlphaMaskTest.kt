package me.snowmii.lumina.engine.material

import me.snowmii.lumina.engine.material.opacity.AtlasAlphaMask
import me.snowmii.lumina.engine.material.opacity.frameOpacity

import kotlin.test.Test
import kotlin.test.assertEquals

class AtlasAlphaMaskTest {
    @Test
    fun preservesEveryOpacityIncludingThresholdBoundaries() {
        for (alpha in 0..255) {
            assertEquals(alpha, frameOpacity(0, 0, 1, 1, 1, 1) { _, _ -> alpha shl 24 })
        }
    }

    @Test
    fun changingAlphaOnEitherFrameSheetAxisRequiresCurrentFrame() {
        val pixels = IntArray(16) { 26 shl 24 }
        val readPixel = { x: Int, y: Int -> pixels[y * 4 + x] }
        assertEquals(26, frameOpacity(0, 0, 2, 2, 4, 4, readPixel))
        for (index in listOf(2, 8, 10)) {
            pixels[index] = 25 shl 24
            assertEquals(AtlasAlphaMask.DYNAMIC_ALPHA, frameOpacity(0, 0, 2, 2, 4, 4, readPixel))
            pixels[index] = 26 shl 24
        }
    }

    @Test
    fun animatedRgbWithConstantAlphaDoesNotRequireTextureSampling() {
        val pixels = intArrayOf(0xA00000FF.toInt(), 0xA0FF0000.toInt(), 0xA000FF00.toInt())
        assertEquals(160, frameOpacity(0, 0, 1, 1, 3, 1) { x, _ -> pixels[x] })
    }

    @Test
    fun unavailablePixelsRequireCurrentTexture() {
        assertEquals(AtlasAlphaMask.DYNAMIC_ALPHA, frameOpacity(0, 0, 16, 16, 8, 8) { _, _ -> error("invalid frame") })
        assertEquals(AtlasAlphaMask.DYNAMIC_ALPHA, AtlasAlphaMask.EMPTY.opacity(0, 0))
    }

    @Test
    fun texelsOutsideTheMaskRequireCurrentTexture() {
        val mask = AtlasAlphaMask(1, 1, intArrayOf(0))
        assertEquals(AtlasAlphaMask.DYNAMIC_ALPHA, mask.opacity(-1, 0))
        assertEquals(AtlasAlphaMask.DYNAMIC_ALPHA, mask.opacity(1, 0))
    }
}

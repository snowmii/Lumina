package me.snowmii.lumina.engine.material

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
    fun packedOpacityHandlesWordBoundariesOddRowsAndSentinel() {
        val values = (0..256).toList()
        val words = IntArray((values.size + 1) / 2)
        for ((index, alpha) in values.withIndex()) {
            words[index / 2] = words[index / 2] or (alpha shl ((index and 1) * 16))
        }
        val mask = AtlasAlphaMask(257, 1, words)
        for ((index, alpha) in values.withIndex()) assertEquals(alpha, mask.opacity(index, 0))
        val oddRows = AtlasAlphaMask(3, 2, intArrayOf(0x00010000, 0x00030002, 0x010000FF))
        assertEquals(3, oddRows.opacity(0, 1))
        assertEquals(255, oddRows.opacity(1, 1))
        assertEquals(256, oddRows.opacity(2, 1))
        assertEquals(256, oddRows.opacity(-1, 0))
        assertEquals(256, oddRows.opacity(3, 0))
    }

    @Test
    fun sparseTexelsAllocateOnlyTouchedPages() {
        val texels = SparseAtlasTexels(1 shl 16, 1 shl 15, AtlasAlphaMask.DYNAMIC_ALPHA)
        texels[100, 200] = 7
        texels[163, 263] = 9
        texels[-1, 0] = 1
        assertEquals(2, texels.pageCount)
        assertEquals(7, texels[100, 200])
        assertEquals(9, texels[163, 263])
        assertEquals(AtlasAlphaMask.DYNAMIC_ALPHA, texels[101, 200])
        assertEquals(AtlasAlphaMask.DYNAMIC_ALPHA, texels[60000, 30000])
    }
}

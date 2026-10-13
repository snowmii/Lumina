package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.resources.metadata.animation.AnimationFrame
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PbrAtlasTest {
    @Test
    fun explicitOrderDurationsAndRepeatedFramesOnlyCopyWhenTexelsChange() {
        val metadata = AnimationMetadataSection(Optional.of(listOf(
            AnimationFrame(2, Optional.of(2)),
            AnimationFrame(2, Optional.of(1)),
            AnimationFrame(0, Optional.of(3)),
        )), Optional.empty(), Optional.empty(), 1, false)
        val animation = checkNotNull(PbrAnimation.create(metadata, 3))
        assertEquals(2, animation.currentIndex)
        assertFalse(animation.tick())
        assertFalse(animation.tick()) // Repeated frame 2 consumes its own duration without a copy.
        assertTrue(animation.tick())
        assertEquals(0, animation.currentIndex)
        assertFalse(animation.tick())
        assertFalse(animation.tick())
        assertTrue(animation.tick())
        assertEquals(2, animation.currentIndex)
    }

    @Test
    fun implicitSequenceAndInvalidMetadataFollowVanillaRules() {
        val implicit = AnimationMetadataSection(Optional.empty(), Optional.empty(), Optional.empty(), 2, false)
        val animation = checkNotNull(PbrAnimation.create(implicit, 2))
        assertEquals(0, animation.currentIndex)
        assertFalse(animation.tick())
        assertTrue(animation.tick())
        assertEquals(1, animation.currentIndex)
        val explicit = AnimationMetadataSection(Optional.of(listOf(
            AnimationFrame(9, Optional.of(1)),
            AnimationFrame(1, Optional.of(0)),
            AnimationFrame(1, Optional.empty()),
            AnimationFrame(0, Optional.of(1)),
        )), Optional.empty(), Optional.empty(), 2, false)
        val filtered = checkNotNull(PbrAnimation.create(explicit, 2))
        assertEquals(1, filtered.currentIndex)
        assertFalse(filtered.tick())
        assertTrue(filtered.tick())
        assertEquals(0, filtered.currentIndex)
    }

    @Test
    fun singleOrNoValidFrameReturnsNull() {
        val single = AnimationMetadataSection(Optional.of(listOf(
            AnimationFrame(0, Optional.of(1))
        )), Optional.empty(), Optional.empty(), 1, false)
        kotlin.test.assertNull(PbrAnimation.create(single, 1))
    }

    @Test
    fun paddingClampsEveryEdgeAndCornerWithoutReadingAdjacentFrames() {
        // Four rectangular frames in a 2x2 sheet; each texel has a distinct material value.
        NativeImage(8, 4, true).use { sheet ->
            for (y in 0..<sheet.height) for (x in 0..<sheet.width) {
                sheet.setPixel(x, y, 0x7F010000 or (y shl 8) or x)
            }
            for (index in 0..<4) paddedPbrFrame(sheet, 4, 2, index, 2).use { padded ->
                assertPaddedFrame(sheet, padded, index)
            }
        }
    }

    private fun assertPaddedFrame(sheet: NativeImage, padded: NativeImage, index: Int) {
        assertEquals(8, padded.width)
        assertEquals(6, padded.height)
        for (y in 0..<6) for (x in 0..<8) {
            val expectedX = index % 2 * 4 + (x - 2).coerceIn(0, 3)
            val expectedY = index / 2 * 2 + (y - 2).coerceIn(0, 1)
            assertEquals(sheet.getPixel(expectedX, expectedY), padded.getPixel(x, y))
        }
    }
}

package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.resources.metadata.animation.AnimationFrame
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.resources.Identifier
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PbrAtlasTest {
    @Test
    fun compactPackingPreservesPaddedCellOffsetsAndLeavesDefaultCellsEmpty() {
        val sprite = PbrSpriteFootprint(Identifier.withDefaultNamespace("test"), 32, 20, 16, 16, 4)
        val packing = checkNotNull(PbrAtlasPacking.create(64, 64, 2, listOf(sprite)))
        val position = packing.positions.getValue(sprite.id)
        assertEquals(sprite.padding, position.padding)
        assertEquals(0, position.x % 4)
        assertEquals(0, position.y % 4)
        assertTrue(3 * packing.width * packing.height < 2 * 64 * 64)
        packing.lookup().use { lookup ->
            val texelCount = 1 + 16 * 16
            assertTrue(lookup.width * (lookup.height - 1) < texelCount)
            assertTrue(lookup.width * lookup.height >= texelCount)
            fun texel(index: Int) = lookup.getPixel(index % lookup.width, index / lookup.width)
            assertEquals(0xA7060602.toInt(), texel(0))
            for (y in 0..<16) for (x in 0..<16) {
                val pixel = texel(1 + y * 16 + x)
                if (x in 8..13 && y in 5..10) {
                    assertEquals(position.x - sprite.x, (pixel ushr 8 and 65535) - 32768)
                    assertEquals(position.y - sprite.y, ((pixel and 255) shl 8 or (pixel ushr 24)) - 32768)
                } else assertEquals(0, pixel)
            }
        }
    }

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
        assertFalse(animation.tick())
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
        NativeImage(8, 4, true).use { sheet ->
            for (y in 0..<sheet.height) for (x in 0..<sheet.width) {
                sheet.setPixel(x, y, 0x7F010000 or (y shl 8) or x)
            }
            for (index in 0..<4) paddedPbrFrame(sheet, 4, 2, index, 2).use { padded ->
                assertPaddedFrame(sheet, padded, index)
                for (row in 0 until padded.height step 4) {
                    val rows = minOf(4, padded.height - row)
                    paddedPbrFrame(sheet, 4, 2, index, 2, row, rows).use { stripe ->
                        assertEquals(rows, stripe.height)
                        for (y in 0..<rows) for (x in 0..<stripe.width) {
                            assertEquals(padded.getPixel(x, row + y), stripe.getPixel(x, y))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun waterFramesAndEveryMipHaveZeroMeanWithoutLosingRipplesHeightOrAo() {
        var frameSize = 16
        var sheet = NativeImage(frameSize * 2, frameSize * 2, true)
        for (frame in 0..<4) {
            val fx = frame % 2
            val fy = frame / 2
            for (y in 0..<frameSize) for (x in 0..<frameSize) {
                val r = 100 + frame * 6 + x * 2
                val g = 110 - frame * 5 + y
                sheet.setPixel(fx * frameSize + x, fy * frameSize + y,
                    (0xA5 shl 24) or (r shl 16) or (g shl 8) or (x + y))
            }
        }
        try {
            while (true) {
                val original = IntArray(sheet.width * sheet.height) {
                    sheet.getPixel(it % sheet.width, it / sheet.width)
                }
                centerWaterNormalFrames(sheet, frameSize, frameSize)
                for (frame in 0..<4) {
                    var sumX = 0
                    var sumY = 0
                    for (index in 0..<frameSize * frameSize) {
                        val x = index % frameSize
                        val y = index / frameSize
                        val px = frame % 2 * frameSize + x
                        val py = frame / 2 * frameSize + y
                        val pixel = sheet.getPixel(px, py)
                        sumX += pixel ushr 16 and 255
                        sumY += pixel ushr 8 and 255
                        assertEquals(original[py * sheet.width + px] and 0xFF0000FF.toInt(),
                            pixel and 0xFF0000FF.toInt())
                        assertEquals(sheet.getPixel(x, y) and 0x00FFFF00, pixel and 0x00FFFF00)
                    }
                    val expected = kotlin.math.round(frameSize * frameSize * 127.5).toInt()
                    assertEquals(expected, sumX)
                    assertEquals(expected, sumY)
                }
                if (frameSize > 1) assertTrue((sheet.getPixel(0, 0) and 0x00FFFF00) !=
                    (sheet.getPixel(frameSize - 1, frameSize - 1) and 0x00FFFF00))
                if (frameSize == 1) break
                val next = NativeImage(sheet.width / 2, sheet.height / 2, true)
                for (y in 0..<next.height) for (x in 0..<next.width) {
                    next.setPixel(x, y, materialMipPixel(IntArray(4) {
                        sheet.getPixel(x * 2 + it.and(1), y * 2 + it.shr(1))
                    }, MaterialMip.NORMAL_AO))
                }
                sheet.close()
                sheet = next
                frameSize /= 2
            }
        } finally {
            sheet.close()
        }
    }

    @Test
    fun centeredSteepWaterNormalsStayInsideTheUnitDisk() {
        NativeImage(2, 2, true).use { steep ->
            val pixels = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
            pixels.forEachIndexed { i, pixel -> steep.setPixel(i % 2, i / 2, pixel) }
            centerWaterNormalFrames(steep, 2, 2)
            var sumX = 0
            var sumY = 0
            for (y in 0..<2) for (x in 0..<2) {
                val pixel = steep.getPixel(x, y)
                val r = pixel ushr 16 and 255
                val g = pixel ushr 8 and 255
                val nx = r / 127.5 - 1.0
                val ny = g / 127.5 - 1.0
                assertTrue(nx * nx + ny * ny <= 1.0)
                sumX += r
                sumY += g
            }
            assertEquals(510, sumX)
            assertEquals(510, sumY)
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

package me.snowmii.lumina.materials

import net.minecraft.client.renderer.texture.Stitcher
import net.minecraft.client.resources.metadata.animation.AnimationFrame
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.resources.Identifier
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PbrAtlasTest {
    @Test
    fun everyTexelLeadsToItsOwnMaterialEvenWhenTinySpritesShiftTheOthers() {
        for (mip in listOf(0, 2)) {
            val padding = 4 shl mip
            val stitcher = Stitcher<PbrSpriteFootprint>(4096, 4096, mip, 3)
            for ((i, size) in listOf(128 to 128, 1 to 1, 34 to 34, 16 to 16, 8 to 8, 128 to 128, 63 to 121, 16 to 16).withIndex()) {
                stitcher.registerSprite(PbrSpriteFootprint(Identifier.withDefaultNamespace("s$i"), 0, 0, size.first, size.second, padding))
            }
            stitcher.stitch()
            val placed = ArrayList<PbrSpriteFootprint>()
            stitcher.gatherSprites { sp, x, y, _ -> placed += sp.copy(x = x, y = y) }
            val mapped = placed.filterNot { it.width == 8 }
            val packing = PbrAtlasPacking.create(1024, 1024, mip, mapped)
            packing.lookup().use { lookup ->
                for (sp in placed) for (y in 0..<sp.height) for (x in 0..<sp.width) {
                    val pixel = lookup.getPixel(sp.x + padding + x shr packing.cellShift, sp.y + padding + y shr packing.cellShift)
                    val position = packing.positions[sp.id]
                    val expected = position?.let { (it.x - sp.x) to (it.y - sp.y) }
                    val offset = if (pixel == 0) null else
                        ((pixel ushr 16 and 255 shl 8) or (pixel ushr 8 and 255)) - LOOKUP_OFFSET_BIAS to
                            ((pixel and 255 shl 8) or (pixel ushr 24)) - LOOKUP_OFFSET_BIAS
                    assertEquals(expected, offset, "mip $mip, ${sp.width}x${sp.height} sprite at $x,$y")
                }
            }
        }
    }

    @Test
    fun aPackWithoutMaterialsMapsNothing() {
        PbrAtlasPacking.create(64, 64, 2, emptyList()).lookup().use { lookup ->
            for (y in 0..<lookup.height) for (x in 0..<lookup.width) assertEquals(0, lookup.getPixel(x, y))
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
        assertNull(PbrAnimation.create(single, 1))
    }

    @Test
    fun paddingClampsEveryEdgeAndCornerWithoutReadingAdjacentFrames() {
        val sheetW = 8
        val sheetH = 4
        val sheet = IntArray(sheetW * sheetH) { i ->
            val x = i % sheetW
            val y = i / sheetW
            0x7F010000 or (y shl 8) or x
        }
        val bytes = ByteArray(8 * 6 * 4)
        for (index in 0..<4) {
            writePaddedPbrFrame(sheet, sheetW, 4, 2, index, 2, bytes)
            for (y in 0..<6) for (x in 0..<8) {
                val expectedX = index % 2 * 4 + (x - 2).coerceIn(0, 3)
                val expectedY = index / 2 * 2 + (y - 2).coerceIn(0, 1)
                val expected = sheet[expectedY * sheetW + expectedX]
                val o = (y * 8 + x) * 4
                val actual = ((bytes[o + 3].toInt() and 255) shl 24) or
                    ((bytes[o].toInt() and 255) shl 16) or
                    ((bytes[o + 1].toInt() and 255) shl 8) or
                    (bytes[o + 2].toInt() and 255)
                assertEquals(expected, actual)
            }
        }
    }

    @Test
    fun waterFramesAndEveryMipHaveZeroMeanWithoutLosingRipplesHeightOrAo() {
        var frameSize = 16
        var sheetW = frameSize * 2
        var sheetH = frameSize * 2
        var sheet = IntArray(sheetW * sheetH)
        for (frame in 0..<4) {
            val fx = frame % 2
            val fy = frame / 2
            for (y in 0..<frameSize) for (x in 0..<frameSize) {
                val r = 100 + frame * 6 + x * 2
                val g = 110 - frame * 5 + y
                sheet[(fy * frameSize + y) * sheetW + fx * frameSize + x] =
                    (0xA5 shl 24) or (r shl 16) or (g shl 8) or (x + y)
            }
        }
        while (true) {
            val original = sheet.copyOf()
            centerWaterNormalFrames(sheet, sheetW, sheetH, frameSize, frameSize)
            for (frame in 0..<4) {
                var sumX = 0
                var sumY = 0
                for (index in 0..<frameSize * frameSize) {
                    val x = index % frameSize
                    val y = index / frameSize
                    val px = frame % 2 * frameSize + x
                    val py = frame / 2 * frameSize + y
                    val pixel = sheet[py * sheetW + px]
                    sumX += pixel ushr 16 and 255
                    sumY += pixel ushr 8 and 255
                    assertEquals(original[py * sheetW + px] and 0xFF0000FF.toInt(), pixel and 0xFF0000FF.toInt())
                    assertEquals(sheet[y * sheetW + x] and 0x00FFFF00, pixel and 0x00FFFF00)
                }
                val expected = kotlin.math.round(frameSize * frameSize * 127.5).toInt()
                assertEquals(expected, sumX)
                assertEquals(expected, sumY)
            }
            if (frameSize > 1) assertTrue((sheet[0] and 0x00FFFF00) != (sheet[(frameSize - 1) * sheetW + frameSize - 1] and 0x00FFFF00))
            if (frameSize == 1) break
            val nextW = sheetW / 2
            val nextH = sheetH / 2
            val next = IntArray(nextW * nextH)
            for (y in 0..<nextH) for (x in 0..<nextW) {
                next[y * nextW + x] = materialMipPixel(IntArray(4) {
                    sheet[(y * 2 + (it shr 1)) * sheetW + x * 2 + (it and 1)]
                }, MaterialMips.NORMAL_AO)
            }
            sheet = next
            sheetW = nextW
            sheetH = nextH
            frameSize /= 2
        }
    }

    @Test
    fun centeredSteepWaterNormalsStayInsideTheUnitDisk() {
        val steep = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        centerWaterNormalFrames(steep, 2, 2, 2, 2)
        var sumX = 0
        var sumY = 0
        for (pixel in steep) {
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

    @Test
    fun horizontalStripsAndTinyMultiFrameSpritesDownsamplePerFrameWithoutBleeding() {
        val framePixels = intArrayOf(
            0x20103040,
            0x60507080,
            0xA090B0C0.toInt(),
            0xE0D0F020.toInt(),
        )
        for ((cols, rows) in listOf(4 to 1, 2 to 2, 1 to 4)) {
            val fw = 4
            val fh = 4
            val w = cols * fw
            val h = rows * fh
            val sheet = IntArray(w * h)
            for (fr in 0..<rows) for (fc in 0..<cols) {
                val pixel = framePixels[fr * cols + fc]
                for (y in 0..<fh) for (x in 0..<fw) {
                    sheet[(fr * fh + y) * w + fc * fw + x] = pixel
                }
            }
            val chain = BlockAtlasIngest.buildRawMipChain(
                sheet, w, h, fw, fh, maxMip = 4, MaterialMips.LINEAR, IntArray(4), constant = false, water = false,
            )
            assertFalse(chain.constant)
            assertEquals(4, chain.frameCount)
            for (lv in 0..4) {
                val mfw = maxOf(1, fw shr lv)
                val mfh = maxOf(1, fh shr lv)
                assertEquals(cols * mfw, chain.levelWidths[lv])
                assertEquals(rows * mfh, chain.levelHeights[lv])
                val level = chain.levels[lv]
                for (fr in 0..<rows) for (fc in 0..<cols) {
                    val expected = framePixels[fr * cols + fc]
                    for (y in 0..<mfh) for (x in 0..<mfw) {
                        assertEquals(expected, level[(fr * mfh + y) * chain.levelWidths[lv] + fc * mfw + x])
                    }
                }
            }
        }
    }
}

package me.snowmii.lumina.materials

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
    fun sparsePackingLeavesUnmappedCellsZeroAndPreservesMappedOffsets() {
        val sprite = PbrSpriteFootprint(Identifier.withDefaultNamespace("test"), 32, 20, 16, 16, 4)
        val packing = checkNotNull(PbrAtlasPacking.create(64, 64, 2, listOf(sprite), sparse = true))
        val position = packing.positions.getValue(sprite.id)
        assertEquals(sprite.padding, position.padding)
        assertEquals(0, position.x % 4)
        assertEquals(0, position.y % 4)
        packing.lookup().use { lookup ->
            assertEquals(0, lookup.getPixel(0, 0))
            assertTrue(lookup.getPixel(sprite.x shr 2, sprite.y shr 2) != 0)
        }
        val empty = checkNotNull(PbrAtlasPacking.create(64, 64, 2, emptyList(), sparse = true))
        empty.lookup().use { lookup ->
            for (y in 0..<lookup.height) for (x in 0..<lookup.width) assertEquals(0, lookup.getPixel(x, y))
        }
    }

    @Test
    fun emissionMipPyramidAveragesDownToOneByOne() {
        val base = ShortArray(16) { idx ->
            java.lang.Float.floatToFloat16(if (idx % 4 == 0) 4f else 0f)
        }
        val mips = bakeEmissionPyramidMips(base, 4, 4, emissionMipLevels(4, 4))
        assertEquals(3, mips.size)
        assertEquals(16, mips[0].size)
        assertEquals(4, mips[1].size)
        assertEquals(1, mips[2].size)
        assertEquals(1f, java.lang.Float.float16ToFloat(mips[2][0]), 1e-3f)
    }

    @Test
    fun powerOfTwoTilePackerAlignsMixedSizesWithoutGlobalInflation() {
        fun sprite(name: String, w: Int, h: Int) = PreparedEmissionSprite(
            Identifier.withDefaultNamespace(name), w, h, arrayOf(arrayOf(ShortArray(w * h))), null,
        )
        val layout = packPowerOfTwoTiles(listOf(
            sprite("big", 64, 64),
            sprite("small_a", 16, 16),
            sprite("small_b", 16, 16),
            sprite("rect", 16, 8),
        ))
        assertEquals(128, layout.width)
        assertEquals(128, layout.height)
        for ((name, tile) in listOf("big" to 64, "small_a" to 16, "small_b" to 16, "rect" to 16)) {
            val (x, y) = layout.positions.getValue(Identifier.withDefaultNamespace(name))
            assertEquals(0, x % tile, "$name x=$x not aligned to $tile")
            assertEquals(0, y % tile, "$name y=$y not aligned to $tile")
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
}

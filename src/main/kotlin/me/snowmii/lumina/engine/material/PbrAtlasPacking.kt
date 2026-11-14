package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.renderer.texture.Stitcher
import net.minecraft.client.renderer.texture.StitcherException
import net.minecraft.resources.Identifier

internal data class PbrSpriteFootprint(
    val id: Identifier, val x: Int, val y: Int, val width: Int, val height: Int, val padding: Int,
) : Stitcher.Entry {
    override fun name(): Identifier = id
    override fun width(): Int = width
    override fun height(): Int = height
}

internal class PbrAtlasPacking private constructor(
    val width: Int,
    val height: Int,
    val positions: Map<Identifier, Position>,
    private val baseWidth: Int,
    private val baseHeight: Int,
    private val mip: Int,
    private val sprites: List<PbrSpriteFootprint>,
) {
    data class Position(val x: Int, val y: Int, val padding: Int)

    fun lookup(): NativeImage {
        val columns = baseWidth shr mip
        val cells = columns * (baseHeight shr mip)
        val image = NativeImage(width, ceilDiv(cells + 1, width), true)
        try {
            image.setPixel(0, 0, (0xa7 shl 24) or (Integer.numberOfTrailingZeros(baseWidth) shl 16) or
                (Integer.numberOfTrailingZeros(baseHeight) shl 8) or mip)
            for (sprite in sprites) {
                val target = positions.getValue(sprite.id)
                val dx = target.x - sprite.x + 32768
                val dy = target.y - sprite.y + 32768
                val packed = ((dy and 255) shl 24) or ((dx ushr 8) shl 16) or ((dx and 255) shl 8) or (dy ushr 8)
                val x0 = sprite.x shr mip
                val y0 = sprite.y shr mip
                val xEnd = ceilDiv(sprite.x + sprite.width + 2 * sprite.padding, 1 shl mip)
                val yEnd = ceilDiv(sprite.y + sprite.height + 2 * sprite.padding, 1 shl mip)
                for (y in y0..<yEnd) for (x in x0..<xEnd) {
                    val index = 1 + y * columns + x
                    image.setPixel(index % width, index / width, packed)
                }
            }
            return image
        } catch (failure: Throwable) {
            image.close()
            throw failure
        }
    }

    companion object {
        fun create(
            baseWidth: Int, baseHeight: Int, mip: Int, sprites: List<PbrSpriteFootprint>,
        ): PbrAtlasPacking? {
            if (mip !in 0..14 || baseWidth !in 1..32767 || baseHeight !in 1..32767 ||
                Integer.bitCount(baseWidth) != 1 || Integer.bitCount(baseHeight) != 1) return null
            val alignment = 1 shl mip
            if (alignment > minOf(baseWidth, baseHeight)) return null
            val padding = sprites.firstOrNull()?.padding ?: alignment
            val anisotropy = padding / alignment
            if (padding % alignment != 0 || Integer.bitCount(anisotropy) != 1 || anisotropy > 16) return null
            if (sprites.any {
                    it.padding != padding || it.x % alignment != 0 || it.y % alignment != 0 ||
                        it.x < 0 || it.y < 0 || it.x + it.width + 2 * padding > baseWidth ||
                        it.y + it.height + 2 * padding > baseHeight
                }) return null
            val limit = maxOf(baseWidth, baseHeight)
            val stitcher = Stitcher<PbrSpriteFootprint>(limit, limit, mip, Integer.numberOfTrailingZeros(anisotropy) + 1)
            for (sprite in sprites) stitcher.registerSprite(sprite)
            try {
                stitcher.stitch()
            } catch (_: StitcherException) {
                return null
            }
            val lookupTexels = (baseWidth shr mip) * (baseHeight shr mip) + 1
            val width = nextPowerOfTwo(maxOf(stitcher.width, alignment, ceilDiv(lookupTexels, limit)))
            val height = nextPowerOfTwo(maxOf(stitcher.height, alignment, ceilDiv(lookupTexels, width)))
            if (width > limit || height > limit || 3L * width * height >= 2L * baseWidth * baseHeight) return null
            if (4L * width * ceilDiv(lookupTexels, width) > PBR_UPLOAD_BYTES_PER_SUBMIT) return null
            val positions = HashMap<Identifier, Position>(sprites.size)
            stitcher.gatherSprites { sprite, x, y, border -> positions[sprite.id] = Position(x, y, border) }
            return PbrAtlasPacking(width, height, positions, baseWidth, baseHeight, mip, sprites)
        }
    }
}

private fun ceilDiv(value: Int, divisor: Int): Int = (value + divisor - 1) / divisor
private fun nextPowerOfTwo(value: Int): Int = if (value == 1) 1 else Integer.highestOneBit(value - 1) shl 1

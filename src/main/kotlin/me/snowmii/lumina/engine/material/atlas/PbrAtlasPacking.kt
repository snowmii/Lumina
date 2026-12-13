package me.snowmii.lumina.engine.material.atlas

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.renderer.texture.Stitcher
import net.minecraft.client.renderer.texture.StitcherException
import net.minecraft.resources.Identifier
import net.minecraft.util.Mth

internal const val LOOKUP_HEADER_TAG = 0xa7
internal const val LOOKUP_MAX_LOG2_DIM = 14
internal const val LOOKUP_OFFSET_BIAS = 32768
private const val LOOKUP_MAX_DIM = 32767
private const val LOOKUP_MAX_ANISOTROPY = 16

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
    val baseWidth: Int,
    val baseHeight: Int,
    val mip: Int,
    private val sprites: List<PbrSpriteFootprint>,
) {
    val lookupWidth: Int = minOf(width, (baseWidth shr mip) * (baseHeight shr mip) + 1)
    data class Position(val x: Int, val y: Int, val padding: Int)

    fun lookup(): NativeImage {
        val columns = baseWidth shr mip
        val cells = columns * (baseHeight shr mip)
        val lookupWidth = minOf(width, cells + 1)
        val image = NativeImage(lookupWidth, Mth.positiveCeilDiv(cells + 1, lookupWidth), true)
        try {
            image.setPixel(0, 0, (LOOKUP_HEADER_TAG shl 24) or (Integer.numberOfTrailingZeros(baseWidth) shl 16) or
                (Integer.numberOfTrailingZeros(baseHeight) shl 8) or mip)
            for (sprite in sprites) {
                val target = positions.getValue(sprite.id)
                val dx = target.x - sprite.x + LOOKUP_OFFSET_BIAS
                val dy = target.y - sprite.y + LOOKUP_OFFSET_BIAS
                val packed = ((dy and 255) shl 24) or ((dx ushr 8) shl 16) or ((dx and 255) shl 8) or (dy ushr 8)
                val x0 = sprite.x shr mip
                val y0 = sprite.y shr mip
                val xEnd = Mth.positiveCeilDiv(sprite.x + sprite.width + 2 * sprite.padding, 1 shl mip)
                val yEnd = Mth.positiveCeilDiv(sprite.y + sprite.height + 2 * sprite.padding, 1 shl mip)
                for (y in y0..<yEnd) for (x in x0..<xEnd) {
                    val index = 1 + y * columns + x
                    image.setPixel(index % lookupWidth, index / lookupWidth, packed)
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
            if (mip !in 0..LOOKUP_MAX_LOG2_DIM || baseWidth !in 1..LOOKUP_MAX_DIM || baseHeight !in 1..LOOKUP_MAX_DIM ||
                Integer.bitCount(baseWidth) != 1 || Integer.bitCount(baseHeight) != 1) return null
            val alignment = 1 shl mip
            if (alignment > minOf(baseWidth, baseHeight)) return null
            val padding = sprites.firstOrNull()?.padding ?: alignment
            val anisotropy = padding / alignment
            if (padding % alignment != 0 || Integer.bitCount(anisotropy) != 1 || anisotropy > LOOKUP_MAX_ANISOTROPY) return null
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
            val width = Mth.smallestEncompassingPowerOfTwo(maxOf(stitcher.width, alignment, Mth.positiveCeilDiv(lookupTexels, limit)))
            val height = Mth.smallestEncompassingPowerOfTwo(maxOf(stitcher.height, alignment, Mth.positiveCeilDiv(lookupTexels, width)))
            if (width > limit || height > limit || 3L * width * height >= 2L * baseWidth * baseHeight) return null
            if (4L * width * Mth.positiveCeilDiv(lookupTexels, width) > PBR_UPLOAD_BYTES_PER_SUBMIT) return null
            val positions = HashMap<Identifier, Position>(sprites.size)
            stitcher.gatherSprites { sprite, x, y, border -> positions[sprite.id] = Position(x, y, border) }
            return PbrAtlasPacking(width, height, positions, baseWidth, baseHeight, mip, sprites)
        }
    }
}

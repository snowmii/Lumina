package me.snowmii.lumina.engine.material

import me.snowmii.lumina.mixin.SpriteContentsAccessor
import net.minecraft.client.renderer.texture.SpriteLoader
import kotlin.math.roundToInt

/**
 * Exact eight-bit opacity, packed as two 16-bit entries per word.
 *
 * [DYNAMIC_ALPHA] marks unavailable texels or alpha that differs between animation frames.
 * Only those entries need a current atlas sample. RGB animation with constant alpha stays fast.
 * The extra bit preserves all 256 alpha values without reserving an actual opacity as a sentinel.
 */
data class AtlasAlphaMask(
    val width: Int,
    val height: Int,
    val words: IntArray,
) {
    fun opacity(x: Int, y: Int): Int {
        if (x !in 0..<width || y !in 0..<height) return DYNAMIC_ALPHA
        val linearPixel = y * width + x
        return (words[linearPixel ushr 1] ushr ((linearPixel and 1) * OPACITY_BITS)) and OPACITY_MASK
    }

    companion object {
        const val DYNAMIC_ALPHA = 256
        private const val OPACITY_BITS = 16
        private const val OPACITY_MASK = 0xFFFF
        val EMPTY = AtlasAlphaMask(0, 0, IntArray(0))
        /** CPU snapshot is readable by mesh workers without initializing render-thread atlases. */
        @Volatile internal var current = EMPTY

        fun build(blocks: SpriteLoader.Preparations): AtlasAlphaMask {
            val width = blocks.width()
            val height = blocks.height()
            if (width <= 0 || height <= 0) return EMPTY
            val totalPixels = width * height
            // Padding and unreadable sprites fall back to the current texture.
            val words = IntArray((totalPixels + 1) ushr 1) { DYNAMIC_ALPHA or (DYNAMIC_ALPHA shl OPACITY_BITS) }

            for ((_, baseSprite) in blocks.regions()) {
                val contents = baseSprite.contents()
                val image = runCatching {
                    (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
                }.getOrNull() ?: continue

                val frameWidth = contents.width()
                val frameHeight = contents.height()
                if (frameWidth <= 0 || frameHeight <= 0) continue

                val pixelAt: (Int, Int) -> Int = image::getPixel
                val x0 = (baseSprite.u0 * width).roundToInt()
                val y0 = (baseSprite.v0 * height).roundToInt()

                for (y in 0..<frameHeight) {
                    val destY = y0 + y
                    if (destY !in 0..<height) continue
                    val destRow = destY * width
                    for (x in 0..<frameWidth) {
                        val destX = x0 + x
                        if (destX !in 0..<width) continue

                        val alpha = frameOpacity(x, y, frameWidth, frameHeight, image.width, image.height, pixelAt)
                        val linearPixel = destRow + destX
                        val wordIdx = linearPixel ushr 1
                        val shift = (linearPixel and 1) * OPACITY_BITS
                        words[wordIdx] = (words[wordIdx] and (OPACITY_MASK shl shift).inv()) or (alpha shl shift)
                    }
                }
            }
            return AtlasAlphaMask(width, height, words)
        }
    }
}

/** Include both frame-sheet axes. Unused frames can only cause an unnecessary texture fallback. */
internal fun frameOpacity(
    x: Int, y: Int,
    frameWidth: Int, frameHeight: Int,
    imageWidth: Int, imageHeight: Int,
    pixelAt: (Int, Int) -> Int,
): Int {
    if (frameWidth <= 0 || frameHeight <= 0 || imageWidth < frameWidth || imageHeight < frameHeight) {
        return AtlasAlphaMask.DYNAMIC_ALPHA
    }
    val alpha = (pixelAt(x, y) ushr 24) and 0xFF
    for (frameY in 0..<imageHeight / frameHeight) {
        for (frameX in 0..<imageWidth / frameWidth) {
            val pixel = pixelAt(frameX * frameWidth + x, frameY * frameHeight + y)
            if (((pixel ushr 24) and 0xFF) != alpha) return AtlasAlphaMask.DYNAMIC_ALPHA
        }
    }
    return alpha
}

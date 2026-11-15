package me.snowmii.lumina.engine.material

import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import net.minecraft.client.renderer.texture.SpriteLoader
import kotlin.math.roundToInt

internal class SparseAtlasTexels(val width: Int, val height: Int, private val empty: Int) {
    private val pagesX = (width + PAGE_MASK) ushr PAGE_SHIFT
    private val pages = arrayOfNulls<ShortArray>(pagesX * ((height + PAGE_MASK) ushr PAGE_SHIFT))

    operator fun get(x: Int, y: Int): Int {
        if (x !in 0..<width || y !in 0..<height) return empty
        val page = pages[(y ushr PAGE_SHIFT) * pagesX + (x ushr PAGE_SHIFT)] ?: return empty
        return page[((y and PAGE_MASK) shl PAGE_SHIFT) or (x and PAGE_MASK)].toInt() and 0xFFFF
    }

    operator fun set(x: Int, y: Int, value: Int) {
        if (x !in 0..<width || y !in 0..<height) return
        val index = (y ushr PAGE_SHIFT) * pagesX + (x ushr PAGE_SHIFT)
        val page = pages[index] ?: ShortArray(PAGE_SIZE * PAGE_SIZE) { empty.toShort() }.also { pages[index] = it }
        page[((y and PAGE_MASK) shl PAGE_SHIFT) or (x and PAGE_MASK)] = value.toShort()
    }

    val pageCount: Int get() = pages.count { it != null }

    private companion object {
        const val PAGE_SHIFT = 6
        const val PAGE_SIZE = 1 shl PAGE_SHIFT
        const val PAGE_MASK = PAGE_SIZE - 1
    }
}

class AtlasAlphaMask internal constructor(private val texels: SparseAtlasTexels) {
    val width: Int get() = texels.width
    val height: Int get() = texels.height

    constructor(width: Int, height: Int, words: IntArray) : this(SparseAtlasTexels(width, height, DYNAMIC_ALPHA).also {
        for (y in 0..<height) for (x in 0..<width) {
            val linearPixel = y * width + x
            it[x, y] = (words[linearPixel ushr 1] ushr ((linearPixel and 1) * 16)) and 0xFFFF
        }
    })

    fun opacity(x: Int, y: Int): Int = texels[x, y]

    internal val pageCount: Int get() = texels.pageCount

    companion object {
        const val DYNAMIC_ALPHA = 256
        val EMPTY = AtlasAlphaMask(SparseAtlasTexels(0, 0, DYNAMIC_ALPHA))
        @Volatile internal var current = EMPTY

        fun build(blocks: SpriteLoader.Preparations): AtlasAlphaMask {
            val width = blocks.width()
            val height = blocks.height()
            if (width <= 0 || height <= 0) return EMPTY
            val texels = SparseAtlasTexels(width, height, DYNAMIC_ALPHA)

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

                for (y in 0..<frameHeight) for (x in 0..<frameWidth) {
                    texels[x0 + x, y0 + y] = frameOpacity(x, y, frameWidth, frameHeight, image.width, image.height, pixelAt)
                }
            }
            return AtlasAlphaMask(texels)
        }
    }
}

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

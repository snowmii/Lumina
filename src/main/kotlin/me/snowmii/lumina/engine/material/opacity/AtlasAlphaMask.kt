package me.snowmii.lumina.engine.material.opacity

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
        val existing = pages[index]
        if (existing == null && value == empty) return
        val page = existing ?: ShortArray(PAGE_SIZE * PAGE_SIZE).also {
            if (empty != 0) it.fill(empty.toShort())
            pages[index] = it
        }
        page[((y and PAGE_MASK) shl PAGE_SHIFT) or (x and PAGE_MASK)] = value.toShort()
    }

    private companion object {
        const val PAGE_SHIFT = 6
        const val PAGE_SIZE = 1 shl PAGE_SHIFT
        const val PAGE_MASK = PAGE_SIZE - 1
    }
}

class AtlasAlphaMask internal constructor(private val texels: SparseAtlasTexels) {
    val width: Int get() = texels.width
    val height: Int get() = texels.height
    private val registries = HashMap<Int, AtlasOpacityRegistry>()

    constructor(width: Int, height: Int, words: IntArray) : this(SparseAtlasTexels(width, height, DYNAMIC_ALPHA).also {
        for (y in 0..<height) for (x in 0..<width) {
            val linearPixel = y * width + x
            it[x, y] = (words[linearPixel ushr 1] ushr ((linearPixel and 1) * 16)) and 0xFFFF
        }
    })

    fun opacity(x: Int, y: Int): Int = texels[x, y]

    internal fun opacityRegistry(maxLevel: Int): AtlasOpacityRegistry = synchronized(registries) {
        registries.getOrPut(maxLevel) { AtlasOpacityRegistry(this, maxLevel) }
    }

    companion object {
        const val DYNAMIC_ALPHA = 256
        val EMPTY = AtlasAlphaMask(SparseAtlasTexels(0, 0, DYNAMIC_ALPHA))
        @Volatile internal var current = EMPTY

        fun build(blocks: SpriteLoader.Preparations): AtlasAlphaMask {
            val width = blocks.width()
            val height = blocks.height()
            if (width <= 0 || height <= 0) return EMPTY
            val texels = SparseAtlasTexels(width, height, DYNAMIC_ALPHA)
            val sprites = blocks.regions().values.toList()
            val tiles = sprites.parallelStream().map { baseSprite ->
                val contents = baseSprite.contents()
                val image = runCatching {
                    (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
                }.getOrNull() ?: return@map null
                val frameWidth = contents.width()
                val frameHeight = contents.height()
                if (frameWidth <= 0 || frameHeight <= 0) return@map null
                val x0 = (baseSprite.u0 * width).roundToInt()
                val y0 = (baseSprite.v0 * height).roundToInt()
                val values = ShortArray(frameWidth * frameHeight)
                val singleFrame = image.width == frameWidth && image.height == frameHeight
                var idx = 0
                for (y in 0..<frameHeight) {
                    for (x in 0..<frameWidth) {
                        values[idx++] = if (singleFrame) {
                            ((image.getPixel(x, y) ushr 24) and 0xFF).toShort()
                        } else {
                            frameOpacity(x, y, frameWidth, frameHeight, image.width, image.height) { px, py ->
                                image.getPixel(px, py)
                            }.toShort()
                        }
                    }
                }
                SpriteTile(x0, y0, frameWidth, frameHeight, values)
            }.toList()

            for (tile in tiles) {
                if (tile == null) continue
                var idx = 0
                for (y in 0..<tile.height) {
                    val ty = tile.y0 + y
                    for (x in 0..<tile.width) {
                        texels[tile.x0 + x, ty] = tile.values[idx++].toInt() and 0xFFFF
                    }
                }
            }
            return AtlasAlphaMask(texels)
        }

        private class SpriteTile(val x0: Int, val y0: Int, val width: Int, val height: Int, val values: ShortArray)
    }
}

internal inline fun frameOpacity(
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
            if (frameX == 0 && frameY == 0) continue
            val pixel = pixelAt(frameX * frameWidth + x, frameY * frameHeight + y)
            if (((pixel ushr 24) and 0xFF) != alpha) return AtlasAlphaMask.DYNAMIC_ALPHA
        }
    }
    return alpha
}

package me.snowmii.lumina.materials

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

    constructor(width: Int, height: Int, words: IntArray) : this(SparseAtlasTexels(width, height, DYNAMIC_ALPHA).also {
        for (y in 0..<height) for (x in 0..<width) {
            val linearPixel = y * width + x
            it[x, y] = (words[linearPixel ushr 1] ushr ((linearPixel and 1) * 16)) and 0xFFFF
        }
    })

    fun opacity(x: Int, y: Int): Int = texels[x, y]

    companion object {
        const val DYNAMIC_ALPHA = 256
        val EMPTY = AtlasAlphaMask(SparseAtlasTexels(0, 0, DYNAMIC_ALPHA))
        @Volatile
        internal var current = EMPTY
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

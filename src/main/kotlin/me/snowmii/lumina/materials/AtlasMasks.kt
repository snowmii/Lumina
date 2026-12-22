package me.snowmii.lumina.materials

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal class SparseAtlasTexels(val width: Int, val height: Int, private val empty: Int) {
    private val pagesX = (width + 63) ushr 6
    private val pages = arrayOfNulls<ShortArray>(pagesX * ((height + 63) ushr 6))

    operator fun get(x: Int, y: Int): Int {
        if (x !in 0..<width || y !in 0..<height) return empty
        val page = pages[(y ushr 6) * pagesX + (x ushr 6)] ?: return empty
        return page[((y and 63) shl 6) or (x and 63)].toInt() and 0xFFFF
    }

    operator fun set(x: Int, y: Int, value: Int) {
        if (x !in 0..<width || y !in 0..<height) return
        val index = (y ushr 6) * pagesX + (x ushr 6)
        val existing = pages[index]
        if (existing == null && value == empty) return
        val page = existing ?: ShortArray(4096).also { if (empty != 0) it.fill(empty.toShort()); pages[index] = it }
        page[((y and 63) shl 6) or (x and 63)] = value.toShort()
    }
}

class AtlasAlphaMask internal constructor(private val texels: SparseAtlasTexels) {
    val width: Int get() = texels.width
    val height: Int get() = texels.height

    constructor(width: Int, height: Int, words: IntArray) : this(
        SparseAtlasTexels(width, height, DYNAMIC_ALPHA).also {
            for (y in 0..<height) for (x in 0..<width) {
                val i = y * width + x
                it[x, y] = (words[i ushr 1] ushr ((i and 1) * 16)) and 0xFFFF
            }
        },
    )

    fun opacity(x: Int, y: Int): Int = texels[x, y]

    companion object {
        const val DYNAMIC_ALPHA = 256
        val EMPTY = AtlasAlphaMask(SparseAtlasTexels(0, 0, DYNAMIC_ALPHA))
        @Volatile
        internal var current = EMPTY
    }
}

internal inline fun frameOpacity(
    x: Int, y: Int, frameWidth: Int, frameHeight: Int, imageWidth: Int, imageHeight: Int, pixelAt: (Int, Int) -> Int,
): Int {
    if (frameWidth <= 0 || frameHeight <= 0 || imageWidth < frameWidth || imageHeight < frameHeight) return AtlasAlphaMask.DYNAMIC_ALPHA
    val alpha = (pixelAt(x, y) ushr 24) and 0xFF
    for (fy in 0..<imageHeight / frameHeight) for (fx in 0..<imageWidth / frameWidth) {
        if ((fx != 0 || fy != 0) && ((pixelAt(fx * frameWidth + x, fy * frameHeight + y) ushr 24) and 0xFF) != alpha) {
            return AtlasAlphaMask.DYNAMIC_ALPHA
        }
    }
    return alpha
}

const val RELIEF_NONE = 0
const val RELIEF_SHARP = 1
const val RELIEF_SMOOTH = 2
internal const val MAX_RELIEF_DEPTH = 0.5f
internal const val DEFAULT_FALLBACK_RELIEF_DEPTH = 0.25f

data class ReliefAnalysis(val mode: Int, val authoredDepth: Float) {
    companion object {
        val NONE = ReliefAnalysis(RELIEF_NONE, 0f)
    }
}

fun analyzeReliefSurface(normalAoPixels: IntArray, stride: Int, width: Int, height: Int): ReliefAnalysis {
    if (width <= 0 || height <= 0) return ReliefAnalysis.NONE
    var minH = 255
    var maxH = 0
    for (y in 0..<height) for (x in 0..<width) {
        val h = normalAoPixels[y * stride + x] and 0xFF
        minH = minOf(minH, h); maxH = maxOf(maxH, h)
    }
    if (minH == maxH) return ReliefAnalysis.NONE
    val scaleU = width * 0.5 / 255.0
    val scaleV = height * 0.5 / 255.0
    var coherence = 0L
    var num = 0.0
    var den = 0.0
    for (y in 0..<height) {
        val row = y * stride
        val prev = (if (y == 0) height - 1 else y - 1) * stride
        val next = (if (y == height - 1) 0 else y + 1) * stride
        for (x in 0..<width) {
            val px = normalAoPixels[row + x]
            val hCur = px and 0xFF
            val hL = normalAoPixels[row + if (x == 0) width - 1 else x - 1] and 0xFF
            val hR = normalAoPixels[row + if (x == width - 1) 0 else x + 1] and 0xFF
            val hU = normalAoPixels[prev + x] and 0xFF
            val hD = normalAoPixels[next + x] and 0xFF
            coherence += (hR - hCur).toLong() * (hCur - hL) + (hD - hCur).toLong() * (hCur - hU)
            val r = px ushr 16 and 0xFF
            val g = px ushr 8 and 0xFF
            val nx = if (r == 128) 0.0 else r / 127.5 - 1.0
            val ny = if (g == 128) 0.0 else g / 127.5 - 1.0
            val nzSq = (1.0 - nx * nx - ny * ny).coerceAtLeast(0.0)
            if (nzSq <= 0.0) continue
            val gx = (hR - hL) * scaleU
            val gy = (hD - hU) * scaleV
            val nz = sqrt(nzSq)
            num += nz * (-nx * gx + ny * gy); den += nzSq * (gx * gx + gy * gy)
        }
    }
    return ReliefAnalysis(
        if (coherence > 0L) RELIEF_SMOOTH else RELIEF_SHARP,
        if (den > 0.0 && num > 0.0) (num / den).toFloat() else 0f,
    )
}

fun calibratePackReliefDepth(authoredDepths: List<Float>): Float {
    val pos = authoredDepths.filter { it > 0f && it.isFinite() }.sorted()
    if (pos.isEmpty()) return DEFAULT_FALLBACK_RELIEF_DEPTH
    val mid = pos.size / 2
    return (if (pos.size % 2 == 1) pos[mid] else (pos[mid - 1] + pos[mid]) * 0.5f).coerceAtMost(MAX_RELIEF_DEPTH)
}

data class ReliefSprite(val x: Int, val y: Int, val width: Int, val height: Int, val mode: Int)

class ReliefSpriteTable(
    private val atlasWidth: Int,
    private val atlasHeight: Int,
    private val sprites: Long2ObjectOpenHashMap<ReliefSprite>,
) {
    fun lookupFullSprite(uMin: Float, vMin: Float, uMax: Float, vMax: Float): ReliefSprite? {
        if (sprites.isEmpty() || atlasWidth <= 0 || atlasHeight <= 0) return null
        val tx0 = uMin * atlasWidth
        val ty0 = vMin * atlasHeight
        val sp = sprites[packOrigin(tx0.roundToInt(), ty0.roundToInt())] ?: return null
        val sw = (uMax - uMin) * atlasWidth
        val sh = (vMax - vMin) * atlasHeight
        return sp.takeIf { abs(tx0 - it.x) <= 0.01f && abs(ty0 - it.y) <= 0.01f && abs(sw - it.width) <= 0.01f && abs(sh - it.height) <= 0.01f }
    }

    companion object {
        val EMPTY = ReliefSpriteTable(0, 0, Long2ObjectOpenHashMap(0))
        fun of(atlasWidth: Int, atlasHeight: Int, entries: Iterable<ReliefSprite>) =
            ReliefSpriteTable(
                atlasWidth,
                atlasHeight,
                Long2ObjectOpenHashMap<ReliefSprite>().apply { entries.forEach { put(packOrigin(it.x, it.y), it) } },
            )

        internal fun packOrigin(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)
    }
}

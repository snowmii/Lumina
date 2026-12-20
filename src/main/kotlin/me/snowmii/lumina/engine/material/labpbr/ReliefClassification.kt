package me.snowmii.lumina.engine.material.labpbr

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.engine.accel.TriangleRecord
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val MAX_RELIEF_DEPTH = 0.5f
internal const val DEFAULT_FALLBACK_RELIEF_DEPTH = 0.25f

private const val FULL_SPRITE_TEXEL_EPS = 0.01f

data class ReliefAnalysis(val mode: Int, val authoredDepth: Float) {
    companion object {
        val NONE = ReliefAnalysis(TriangleRecord.RELIEF_MODE_NONE, 0f)
    }
}

fun analyzeReliefSurface(normalAoPixels: IntArray, stride: Int, width: Int, height: Int): ReliefAnalysis {
    if (width <= 0 || height <= 0) return ReliefAnalysis.NONE
    var minH = 255
    var maxH = 0
    for (y in 0..<height) {
        val row = y * stride
        for (x in 0..<width) {
            val h = normalAoPixels[row + x] and 0xFF
            if (h < minH) minH = h
            if (h > maxH) maxH = h
        }
    }
    if (minH == maxH) return ReliefAnalysis.NONE

    val scaleU = width * 0.5 / 255.0
    val scaleV = height * 0.5 / 255.0
    var gradientCoherence = 0L
    var depthNum = 0.0
    var depthDen = 0.0
    for (y in 0..<height) {
        val yPrev = (if (y == 0) height - 1 else y - 1) * stride
        val yRow = y * stride
        val yNext = (if (y == height - 1) 0 else y + 1) * stride
        for (x in 0..<width) {
            val xPrev = if (x == 0) width - 1 else x - 1
            val xNext = if (x == width - 1) 0 else x + 1
            val pixel = normalAoPixels[yRow + x]
            val hCur = pixel and 0xFF
            val hLeft = normalAoPixels[yRow + xPrev] and 0xFF
            val hRight = normalAoPixels[yRow + xNext] and 0xFF
            val hUp = normalAoPixels[yPrev + x] and 0xFF
            val hDown = normalAoPixels[yNext + x] and 0xFF

            gradientCoherence += (hRight - hCur).toLong() * (hCur - hLeft) +
                (hDown - hCur).toLong() * (hCur - hUp)

            val r = pixel shr 16 and 0xFF
            val g = pixel shr 8 and 0xFF
            val nx = if (r == 128) 0.0 else r / 127.5 - 1.0
            val ny = if (g == 128) 0.0 else g / 127.5 - 1.0
            val nzSq = (1.0 - nx * nx - ny * ny).coerceAtLeast(0.0)
            if (nzSq <= 0.0) continue
            val gx = (hRight - hLeft) * scaleU
            val gy = (hDown - hUp) * scaleV
            val nz = sqrt(nzSq)
            depthNum += nz * (-nx * gx + ny * gy)
            depthDen += nzSq * (gx * gx + gy * gy)
        }
    }

    val mode = if (gradientCoherence > 0L) {
        TriangleRecord.RELIEF_MODE_SMOOTH
    } else {
        TriangleRecord.RELIEF_MODE_SHARP
    }
    val authoredDepth = if (depthDen > 0.0 && depthNum > 0.0) (depthNum / depthDen).toFloat() else 0f
    return ReliefAnalysis(mode, authoredDepth)
}

fun calibratePackReliefDepth(authoredDepths: List<Float>): Float {
    val positive = authoredDepths.filter { it > 0f && it.isFinite() }.sorted()
    if (positive.isEmpty()) return DEFAULT_FALLBACK_RELIEF_DEPTH
    val mid = positive.size / 2
    val median = if (positive.size % 2 == 1) {
        positive[mid]
    } else {
        (positive[mid - 1] + positive[mid]) * 0.5f
    }
    return median.coerceAtMost(MAX_RELIEF_DEPTH)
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
        val x0 = tx0.roundToInt()
        val y0 = ty0.roundToInt()
        val sprite = sprites[packOrigin(x0, y0)] ?: return null
        if (abs(tx0 - sprite.x) > FULL_SPRITE_TEXEL_EPS || abs(ty0 - sprite.y) > FULL_SPRITE_TEXEL_EPS) return null
        val spanW = (uMax - uMin) * atlasWidth
        val spanH = (vMax - vMin) * atlasHeight
        if (abs(spanW - sprite.width) > FULL_SPRITE_TEXEL_EPS || abs(spanH - sprite.height) > FULL_SPRITE_TEXEL_EPS) return null
        return sprite
    }

    companion object {
        val EMPTY = ReliefSpriteTable(0, 0, Long2ObjectOpenHashMap(0))

        fun of(atlasWidth: Int, atlasHeight: Int, entries: Iterable<ReliefSprite>): ReliefSpriteTable {
            val map = Long2ObjectOpenHashMap<ReliefSprite>()
            for (sprite in entries) map.put(packOrigin(sprite.x, sprite.y), sprite)
            return ReliefSpriteTable(atlasWidth, atlasHeight, map)
        }

        internal fun packOrigin(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)
    }
}

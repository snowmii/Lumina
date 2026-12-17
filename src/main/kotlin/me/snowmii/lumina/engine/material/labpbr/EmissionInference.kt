package me.snowmii.lumina.engine.material.labpbr

import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.sqrt

private const val CHANNEL_MAX = 255f
private const val OKLAB_CHROMA_SCALE = 2f
private const val HK_CHROMA_WEIGHT = 0.75f
private const val MIN_BRIGHTNESS_GAP = 0.16f
private const val KMEANS_MAX_ITERATIONS = 16
private const val MIN_SPREAD_SQ = 1e-6f

private val SRGB_TO_LINEAR = FloatArray(256) { channel ->
    val c = channel / CHANNEL_MAX
    if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
}

internal fun brightTexelMask(argb: IntArray, pixelCount: Int = argb.size): BooleanArray {
    var visible = 0
    for (i in 0..<pixelCount) if (argb[i] ushr 24 != 0) visible++
    if (visible == 0) return BooleanArray(pixelCount)

    val indices = IntArray(visible)
    val ls = FloatArray(visible)
    val `as` = FloatArray(visible)
    val bs = FloatArray(visible)

    var seed0 = 0
    var minBrightness = Float.POSITIVE_INFINITY
    var v = 0
    for (i in 0..<pixelCount) {
        val px = argb[i]
        if (px ushr 24 == 0) continue
        val r = SRGB_TO_LINEAR[px ushr 16 and 255]
        val g = SRGB_TO_LINEAR[px ushr 8 and 255]
        val b = SRGB_TO_LINEAR[px and 255]
        val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
        val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
        val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
        val okL = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
        val okA = (1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s) * OKLAB_CHROMA_SCALE
        val okB = (0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s) * OKLAB_CHROMA_SCALE
        indices[v] = i
        ls[v] = okL
        `as`[v] = okA
        bs[v] = okB
        val brightness = perceivedBrightness(okL, okA, okB)
        if (brightness < minBrightness) {
            minBrightness = brightness
            seed0 = v
        }
        v++
    }

    var c0L = ls[seed0]
    var c0A = `as`[seed0]
    var c0B = bs[seed0]
    var seed1 = seed0
    var maxDistSq = 0f
    for (i in 0..<visible) {
        val d = distSq(ls[i], `as`[i], bs[i], c0L, c0A, c0B)
        if (d > maxDistSq) {
            maxDistSq = d
            seed1 = i
        }
    }
    if (maxDistSq < MIN_SPREAD_SQ) return allVisible(argb, pixelCount)

    var c1L = ls[seed1]
    var c1A = `as`[seed1]
    var c1B = bs[seed1]
    val cluster = ByteArray(visible)
    for (iter in 0..<KMEANS_MAX_ITERATIONS) {
        var changed = false
        var s0L = 0f; var s0A = 0f; var s0B = 0f; var n0 = 0
        var s1L = 0f; var s1A = 0f; var s1B = 0f; var n1 = 0
        for (i in 0..<visible) {
            val k: Byte = if (distSq(ls[i], `as`[i], bs[i], c1L, c1A, c1B) < distSq(ls[i], `as`[i], bs[i], c0L, c0A, c0B)) 1 else 0
            if (k != cluster[i]) {
                cluster[i] = k
                changed = true
            }
            if (k == 0.toByte()) {
                s0L += ls[i]; s0A += `as`[i]; s0B += bs[i]; n0++
            } else {
                s1L += ls[i]; s1A += `as`[i]; s1B += bs[i]; n1++
            }
        }
        if (n0 == 0 || n1 == 0) return allVisible(argb, pixelCount)
        c0L = s0L / n0; c0A = s0A / n0; c0B = s0B / n0
        c1L = s1L / n1; c1A = s1A / n1; c1B = s1B / n1
        if (!changed) break
    }

    val b0 = perceivedBrightness(c0L, c0A, c0B)
    val b1 = perceivedBrightness(c1L, c1A, c1B)
    val litCluster: Byte = if (b1 >= b0) 1 else 0
    val gap = if (b1 >= b0) b1 - b0 else b0 - b1
    if (gap < MIN_BRIGHTNESS_GAP) return allVisible(argb, pixelCount)

    val mask = BooleanArray(pixelCount)
    for (i in 0..<visible) {
        if (cluster[i] == litCluster) mask[indices[i]] = true
    }
    return mask
}

private fun allVisible(argb: IntArray, pixelCount: Int): BooleanArray =
    BooleanArray(pixelCount) { argb[it] ushr 24 != 0 }

private fun perceivedBrightness(l: Float, a: Float, b: Float): Float =
    l + HK_CHROMA_WEIGHT * sqrt(a * a + b * b)

private fun distSq(l0: Float, a0: Float, b0: Float, l1: Float, a1: Float, b1: Float): Float {
    val dl = l0 - l1
    val da = a0 - a1
    val db = b0 - b1
    return dl * dl + da * da + db * db
}

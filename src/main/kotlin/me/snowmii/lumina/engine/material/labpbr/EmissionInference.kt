package me.snowmii.lumina.engine.material.labpbr

import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.sqrt

private const val CHANNEL_MAX = 255f
private const val OKLAB_CHROMA_SCALE = 2f
private const val HK_CHROMA_WEIGHT = 0.75f
private const val MIN_BRIGHTNESS_GAP = 0.16f
private const val MAX_UNIMODAL_CHROMA_DIST = 0.28f
private const val TRI_CHROMA_GAP = 0.14f
private const val TRI_MID_MAX_CHROMA = 0.14f
private const val TRI_MID_MAX_LIGHTNESS = 0.90f
private const val TRI_MIN_TOP_HK_GAP = 0.08f
private const val HUE_SHIFT_MAX_COS = 0.92f
private const val HUE_SHIFT_MIN_HK_GAP = 0.26f
private const val HUE_SHIFT_MIN_L_GAP = 0.20f
private const val HUE_SHIFT_MIN_CHROMA_GAP = 0.05f
private const val HUE_SHIFT_MAX_TOP_SHARE = 0.22f
private const val HUE_SHIFT_MIN_MID_SHARE = 0.28f
private const val SMALL_CORE_MAX_SHARE = 0.08f
private const val SMALL_CORE_MID_HK_GAP = 0.25f
private const val SMALL_CORE_MID_MIN_CHROMA = 0.20f
private const val SMALL_CORE_MID_CHROMA_GAP = 0.15f
private const val INCANDESCENT_MIN_L_STEP = 0.10f
private const val INCANDESCENT_MIN_CHROMA_DROP = 0.05f
private const val INCANDESCENT_SOFT_CHROMA_DROP = 0.025f
private const val INCANDESCENT_SAME_HUE_SLOPE = 0.25f
private const val INCANDESCENT_HIGH_RIM_CHROMA = 0.28f
private const val INCANDESCENT_MIN_HOST_HK = 0.62f
private const val INCANDESCENT_MIN_HOST_L = 0.48f
private const val INCANDESCENT_FLOOR_SCALE = 0.55f
private const val LUM_GRADIENT_MIN_L_STEP = 0.15f
private const val LUM_GRADIENT_MAX_CHROMA_SLOPE = 0.28f
private const val LUM_GRADIENT_MAX_CHROMA_RISE = 0.06f
private const val LUM_GRADIENT_MIN_HOST_L = 0.45f
private const val LUM_GRADIENT_MIN_HOST_HK = 0.56f
private const val LUM_GRADIENT_VALLEY_MARGIN = 0.25f
private const val LUM_GRADIENT_MIN_VALLEY_SHARE = 0.025f
private const val LUM_GRADIENT_FLOOR_SCALE = 0.65f
private const val SOFT_MARGIN_WIDTH = 0.25f
private const val KMEANS_MAX_ITERATIONS = 12
private const val MIN_SPREAD_SQ = 1e-6f
private const val MAX_CLUSTER_SAMPLES = 256

private val SRGB_TO_LINEAR = FloatArray(256) { channel ->
    val c = channel / CHANNEL_MAX
    if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
}

internal class EmissionInferenceScratch {
    val indices = IntArray(MAX_CLUSTER_SAMPLES)
    val ls = FloatArray(MAX_CLUSTER_SAMPLES)
    val `as` = FloatArray(MAX_CLUSTER_SAMPLES)
    val bs = FloatArray(MAX_CLUSTER_SAMPLES)
    val cluster = ByteArray(MAX_CLUSTER_SAMPLES)
    val cL = FloatArray(3)
    val cA = FloatArray(3)
    val cB = FloatArray(3)
    val cCount = IntArray(3)
    val triL = FloatArray(3)
    val triA = FloatArray(3)
    val triB = FloatArray(3)
    val triCount = IntArray(3)
}

internal fun inferEmissionWeights(
    argb: IntArray,
    pixelCount: Int = argb.size,
    scratch: EmissionInferenceScratch = EmissionInferenceScratch(),
): FloatArray = FloatArray(pixelCount).also { inferEmissionWeights(argb, it, pixelCount, scratch) }

internal fun inferEmissionWeights(
    argb: IntArray,
    outWeights: FloatArray,
    pixelCount: Int = argb.size,
    scratch: EmissionInferenceScratch = EmissionInferenceScratch(),
) {
    var visible = 0
    for (i in 0..<pixelCount) if (argb[i] ushr 24 != 0) visible++
    if (visible == 0) {
        outWeights.fill(0f, 0, pixelCount)
        return
    }

    val step = maxOf(1, (visible + MAX_CLUSTER_SAMPLES - 1) / MAX_CLUSTER_SAMPLES)
    val indices = scratch.indices
    val ls = scratch.ls
    val `as` = scratch.`as`
    val bs = scratch.bs

    var sampleCount = 0
    var seenVisible = 0
    var seed0 = 0
    var minHk = Float.POSITIVE_INFINITY
    var maxChromaSq = 0f
    for (i in 0..<pixelCount) {
        val px = argb[i]
        if (px ushr 24 == 0) continue
        val take = (seenVisible % step == 0) && sampleCount < MAX_CLUSTER_SAMPLES
        seenVisible++
        if (!take) continue
        toOklab(px) { l, a, b ->
            indices[sampleCount] = i
            ls[sampleCount] = l
            `as`[sampleCount] = a
            bs[sampleCount] = b
            val cSq = a * a + b * b
            if (cSq > maxChromaSq) maxChromaSq = cSq
            val hk = l + HK_CHROMA_WEIGHT * sqrt(cSq)
            if (hk < minHk) {
                minHk = hk
                seed0 = sampleCount
            }
            sampleCount++
        }
    }

    val exactSamples = step == 1 && sampleCount == visible
    val cL = scratch.cL
    val cA = scratch.cA
    val cB = scratch.cB
    val cCount = scratch.cCount
    val k2 = runKMeans(2, seed0, sampleCount, ls, `as`, bs, scratch.cluster, cL, cA, cB, cCount)
    if (k2 < 2) {
        fillAllVisible(argb, outWeights, pixelCount)
        return
    }

    val cC0 = hypot2(cA[0], cB[0])
    val cC1 = hypot2(cA[1], cB[1])
    val hk0 = cL[0] + HK_CHROMA_WEIGHT * cC0
    val hk1 = cL[1] + HK_CHROMA_WEIGHT * cC1
    val lit2 = if (hk1 >= hk0) 1 else 0
    val host2 = 1 - lit2
    val gap2 = if (hk1 >= hk0) hk1 - hk0 else hk0 - hk1

    var emitMask = 1 shl lit2
    var hostMask = 1 shl host2
    var useTri = false

    if (maxChromaSq >= TRI_CHROMA_GAP * TRI_CHROMA_GAP) {
        val triL = scratch.triL
        val triA = scratch.triA
        val triB = scratch.triB
        val triCount = scratch.triCount
        val k3 = runKMeans(3, seed0, sampleCount, ls, `as`, bs, scratch.cluster, triL, triA, triB, triCount)
        if (k3 == 3) {
            val tC0 = hypot2(triA[0], triB[0])
            val tC1 = hypot2(triA[1], triB[1])
            val tC2 = hypot2(triA[2], triB[2])
            val tHk0 = triL[0] + HK_CHROMA_WEIGHT * tC0
            val tHk1 = triL[1] + HK_CHROMA_WEIGHT * tC1
            val tHk2 = triL[2] + HK_CHROMA_WEIGHT * tC2
            var dIdx = 0
            var mIdx = 1
            var lIdx = 2
            if (hkOf(dIdx, tHk0, tHk1, tHk2) > hkOf(mIdx, tHk0, tHk1, tHk2)) { val tmp = dIdx; dIdx = mIdx; mIdx = tmp }
            if (hkOf(mIdx, tHk0, tHk1, tHk2) > hkOf(lIdx, tHk0, tHk1, tHk2)) { val tmp = mIdx; mIdx = lIdx; lIdx = tmp }
            if (hkOf(dIdx, tHk0, tHk1, tHk2) > hkOf(mIdx, tHk0, tHk1, tHk2)) { val tmp = dIdx; dIdx = mIdx; mIdx = tmp }

            val dC = hkOf(dIdx, tC0, tC1, tC2)
            val mC = hkOf(mIdx, tC0, tC1, tC2)
            val lC = hkOf(lIdx, tC0, tC1, tC2)
            val dHk = hkOf(dIdx, tHk0, tHk1, tHk2)
            val mHk = hkOf(mIdx, tHk0, tHk1, tHk2)
            val lHk = hkOf(lIdx, tHk0, tHk1, tHk2)

            val neutralFrameSplit =
                lC - mC >= TRI_CHROMA_GAP &&
                    mC < TRI_MID_MAX_CHROMA &&
                    lHk - mHk >= TRI_MIN_TOP_HK_GAP &&
                    triL[mIdx] < TRI_MID_MAX_LIGHTNESS
            val cosMidLit = (triA[mIdx] * triA[lIdx] + triB[mIdx] * triB[lIdx]) / (mC * lC).coerceAtLeast(1e-6f)
            val hueShiftedSmallEmitter =
                mC >= TRI_MID_MAX_CHROMA &&
                    cosMidLit <= HUE_SHIFT_MAX_COS &&
                    lHk - mHk >= HUE_SHIFT_MIN_HK_GAP &&
                    triL[lIdx] - triL[mIdx] >= HUE_SHIFT_MIN_L_GAP &&
                    lC - mC >= HUE_SHIFT_MIN_CHROMA_GAP &&
                    triCount[lIdx] <= sampleCount * HUE_SHIFT_MAX_TOP_SHARE &&
                    triCount[mIdx] >= sampleCount * HUE_SHIFT_MIN_MID_SHARE
            val smallCoreWithChromaticBody =
                triCount[lIdx] < sampleCount * SMALL_CORE_MAX_SHARE &&
                    mHk - dHk >= SMALL_CORE_MID_HK_GAP &&
                    mC >= SMALL_CORE_MID_MIN_CHROMA &&
                    mC - dC >= SMALL_CORE_MID_CHROMA_GAP

            if (neutralFrameSplit || hueShiftedSmallEmitter || smallCoreWithChromaticBody) {
                useTri = true
                for (j in 0..<3) {
                    cL[j] = triL[j]
                    cA[j] = triA[j]
                    cB[j] = triB[j]
                }
                if (neutralFrameSplit || hueShiftedSmallEmitter) {
                    emitMask = 1 shl lIdx
                    hostMask = (1 shl dIdx) or (1 shl mIdx)
                } else {
                    emitMask = (1 shl lIdx) or (1 shl mIdx)
                    hostMask = 1 shl dIdx
                }
            }
        }
    }

    if (!useTri) {
        val chromaDist = hypot2(cA[lit2] - cA[host2], cB[lit2] - cB[host2])
        if (gap2 < MIN_BRIGHTNESS_GAP && chromaDist < MAX_UNIMODAL_CHROMA_DIST) {
            fillAllVisible(argb, outWeights, pixelCount)
            return
        }
        val litC = if (lit2 == 1) cC1 else cC0
        val hostC = if (host2 == 1) cC1 else cC0
        val litHk = if (lit2 == 1) hk1 else hk0
        val hostHk = if (host2 == 1) hk1 else hk0
        val dL = cL[lit2] - cL[host2]
        val dC = litC - hostC
        val dotAb = cA[lit2] * cA[host2] + cB[lit2] * cB[host2]
        val sameHue = dotAb >= 0f || litC < 0.08f || hostC < 0.08f
        val isCoolingRidge =
            dL > INCANDESCENT_MIN_L_STEP &&
                sameHue &&
                hostHk >= INCANDESCENT_MIN_HOST_HK &&
                cL[host2] >= INCANDESCENT_MIN_HOST_L &&
                (
                    dC < -INCANDESCENT_MIN_CHROMA_DROP ||
                        (
                            dC < -INCANDESCENT_SOFT_CHROMA_DROP &&
                                (chromaDist <= INCANDESCENT_SAME_HUE_SLOPE * dL || hostC >= INCANDESCENT_HIGH_RIM_CHROMA)
                            )
                    )
        val isLuminanceGradient =
            !isCoolingRidge &&
                dL > LUM_GRADIENT_MIN_L_STEP &&
                chromaDist <= LUM_GRADIENT_MAX_CHROMA_SLOPE * dL &&
                dC <= LUM_GRADIENT_MAX_CHROMA_RISE &&
                cL[host2] >= LUM_GRADIENT_MIN_HOST_L &&
                hostHk >= LUM_GRADIENT_MIN_HOST_HK &&
                transitionValleyShare(sampleCount, ls, `as`, bs, cL[lit2], cA[lit2], cB[lit2], cL[host2], cA[host2], cB[host2]) >=
                LUM_GRADIENT_MIN_VALLEY_SHARE
        if (isCoolingRidge || isLuminanceGradient) {
            val lo = hostHk * (if (isCoolingRidge) INCANDESCENT_FLOOR_SCALE else LUM_GRADIENT_FLOOR_SCALE)
            val invSpan = 1f / (litHk - lo).coerceAtLeast(1e-4f)
            if (exactSamples) {
                outWeights.fill(0f, 0, pixelCount)
                for (s in 0..<sampleCount) {
                    val hk = ls[s] + HK_CHROMA_WEIGHT * hypot2(`as`[s], bs[s])
                    outWeights[indices[s]] = gradientWeight(hk, lo, invSpan, smooth = isLuminanceGradient)
                }
            } else {
                for (i in 0..<pixelCount) {
                    val px = argb[i]
                    if (px ushr 24 == 0) {
                        outWeights[i] = 0f
                    } else {
                        outWeights[i] = gradientWeight(pixelHk(px), lo, invSpan, smooth = isLuminanceGradient)
                    }
                }
            }
            return
        }
    }

    val clusterCount = if (useTri) 3 else 2
    if (exactSamples) {
        outWeights.fill(0f, 0, pixelCount)
        for (s in 0..<sampleCount) {
            outWeights[indices[s]] = softClusterWeight(ls[s], `as`[s], bs[s], clusterCount, emitMask, hostMask, cL, cA, cB)
        }
    } else {
        for (i in 0..<pixelCount) {
            val px = argb[i]
            if (px ushr 24 == 0) {
                outWeights[i] = 0f
            } else {
                toOklab(px) { okL, okA, okB ->
                    outWeights[i] = softClusterWeight(okL, okA, okB, clusterCount, emitMask, hostMask, cL, cA, cB)
                }
            }
        }
    }
}

private fun runKMeans(
    k: Int,
    seed0: Int,
    n: Int,
    ls: FloatArray,
    `as`: FloatArray,
    bs: FloatArray,
    assign: ByteArray,
    cL: FloatArray,
    cA: FloatArray,
    cB: FloatArray,
    cCount: IntArray,
): Int {
    cL[0] = ls[seed0]
    cA[0] = `as`[seed0]
    cB[0] = bs[seed0]
    var actualK = 1
    while (actualK < k) {
        var bestIdx = -1
        var bestDistSq = 0f
        for (i in 0..<n) {
            var minDistSq = Float.POSITIVE_INFINITY
            for (c in 0..<actualK) {
                val d = distSq(ls[i], `as`[i], bs[i], cL[c], cA[c], cB[c])
                if (d < minDistSq) minDistSq = d
            }
            if (minDistSq > bestDistSq) {
                bestDistSq = minDistSq
                bestIdx = i
            }
        }
        if (bestIdx < 0 || bestDistSq < MIN_SPREAD_SQ) break
        cL[actualK] = ls[bestIdx]
        cA[actualK] = `as`[bestIdx]
        cB[actualK] = bs[bestIdx]
        actualK++
    }
    if (actualK < k) return actualK

    assign.fill(-1, 0, n)
    for (iter in 0..<KMEANS_MAX_ITERATIONS) {
        var changed = false
        var s0L = 0f; var s0A = 0f; var s0B = 0f; var n0 = 0
        var s1L = 0f; var s1A = 0f; var s1B = 0f; var n1 = 0
        var s2L = 0f; var s2A = 0f; var s2B = 0f; var n2 = 0
        for (i in 0..<n) {
            val l = ls[i]; val a = `as`[i]; val b = bs[i]
            val d0 = distSq(l, a, b, cL[0], cA[0], cB[0])
            val d1 = distSq(l, a, b, cL[1], cA[1], cB[1])
            var best = if (d1 < d0) 1 else 0
            var bestD = if (d1 < d0) d1 else d0
            if (k == 3) {
                val d2 = distSq(l, a, b, cL[2], cA[2], cB[2])
                if (d2 < bestD) best = 2
            }
            if (assign[i].toInt() != best) {
                assign[i] = best.toByte()
                changed = true
            }
            when (best) {
                0 -> { s0L += l; s0A += a; s0B += b; n0++ }
                1 -> { s1L += l; s1A += a; s1B += b; n1++ }
                else -> { s2L += l; s2A += a; s2B += b; n2++ }
            }
        }
        if (n0 == 0 || n1 == 0 || (k == 3 && n2 == 0)) return 1
        cL[0] = s0L / n0; cA[0] = s0A / n0; cB[0] = s0B / n0; cCount[0] = n0
        cL[1] = s1L / n1; cA[1] = s1A / n1; cB[1] = s1B / n1; cCount[1] = n1
        if (k == 3) {
            cL[2] = s2L / n2; cA[2] = s2A / n2; cB[2] = s2B / n2; cCount[2] = n2
        }
        if (!changed) break
    }
    return k
}

private fun softClusterWeight(
    l: Float,
    a: Float,
    b: Float,
    clusterCount: Int,
    emitMask: Int,
    hostMask: Int,
    cL: FloatArray,
    cA: FloatArray,
    cB: FloatArray,
): Float {
    var minEmitSq = Float.POSITIVE_INFINITY
    var minHostSq = Float.POSITIVE_INFINITY
    for (j in 0..<clusterCount) {
        val dSq = distSq(l, a, b, cL[j], cA[j], cB[j])
        val bit = 1 shl j
        if ((emitMask and bit) != 0 && dSq < minEmitSq) minEmitSq = dSq
        if ((hostMask and bit) != 0 && dSq < minHostSq) minHostSq = dSq
    }
    val dEmit = sqrt(minEmitSq)
    val dHost = sqrt(minHostSq)
    val denom = dHost + dEmit
    if (denom <= 1e-6f) return 1f
    val margin = (dHost - dEmit) / denom
    val u = (margin / SOFT_MARGIN_WIDTH).coerceIn(0f, 1f)
    return u * u * (3f - 2f * u)
}

private fun transitionValleyShare(
    n: Int,
    ls: FloatArray,
    `as`: FloatArray,
    bs: FloatArray,
    litL: Float,
    litA: Float,
    litB: Float,
    hostL: Float,
    hostA: Float,
    hostB: Float,
): Float {
    var mid = 0
    for (i in 0..<n) {
        val dEmit = sqrt(distSq(ls[i], `as`[i], bs[i], litL, litA, litB))
        val dHost = sqrt(distSq(ls[i], `as`[i], bs[i], hostL, hostA, hostB))
        val denom = dHost + dEmit
        if (denom > 1e-6f && kotlin.math.abs(dHost - dEmit) < LUM_GRADIENT_VALLEY_MARGIN * denom) mid++
    }
    return mid.toFloat() / n
}

private fun gradientWeight(hk: Float, lo: Float, invSpan: Float, smooth: Boolean): Float {
    val u = ((hk - lo) * invSpan).coerceIn(0f, 1f)
    return if (smooth) u * u * (3f - 2f * u) else u
}

private fun fillAllVisible(argb: IntArray, outWeights: FloatArray, pixelCount: Int) {
    for (i in 0..<pixelCount) outWeights[i] = if (argb[i] ushr 24 != 0) 1f else 0f
}

private fun hkOf(index: Int, v0: Float, v1: Float, v2: Float): Float = when (index) {
    0 -> v0
    1 -> v1
    else -> v2
}

private inline fun toOklab(px: Int, consumer: (l: Float, a: Float, b: Float) -> Unit) {
    val r = SRGB_TO_LINEAR[px ushr 16 and 255]
    val g = SRGB_TO_LINEAR[px ushr 8 and 255]
    val b = SRGB_TO_LINEAR[px and 255]
    val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
    val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
    val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
    val okL = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
    val okA = (1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s) * OKLAB_CHROMA_SCALE
    val okB = (0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s) * OKLAB_CHROMA_SCALE
    consumer(okL, okA, okB)
}

private fun pixelHk(px: Int): Float {
    var result = 0f
    toOklab(px) { okL, okA, okB -> result = okL + HK_CHROMA_WEIGHT * hypot2(okA, okB) }
    return result
}

private fun hypot2(a: Float, b: Float): Float = sqrt(a * a + b * b)

private fun distSq(l0: Float, a0: Float, b0: Float, l1: Float, a1: Float, b1: Float): Float {
    val dl = l0 - l1
    val da = a0 - a1
    val db = b0 - b1
    return dl * dl + da * da + db * db
}

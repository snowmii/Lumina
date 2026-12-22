package me.snowmii.lumina.materials

import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val EMISSION_UNMAPPED = 255
internal const val EMISSION_AUTHORED_MAX = EMISSION_UNMAPPED - 1
private const val FLAT_NORMAL = 128
private const val POROSITY_KIND_FLAG = 128
private const val DEFAULT_DIELECTRIC_CODE = 10
private const val WATER_MAX_RADIUS = 126.0

internal fun argb(a: Int, r: Int, g: Int, b: Int): Int = (a shl 24) or (r shl 16) or (g shl 8) or b
internal fun encodeEmissionByte(value: Float): Int = (value.coerceIn(0f, 1f) * EMISSION_AUTHORED_MAX).roundToInt()
internal fun withEmissionByte(material: Int, emissionByte: Int): Int =
    (material and 0xFFFF00FF.toInt()) or ((emissionByte and 255) shl 8)

internal fun unmappedEmissionPixel(material: Int): Int = withEmissionByte(material, EMISSION_UNMAPPED)

object LabPbrAdapter {
    const val DEFAULT_POROSITY = 0.3f
    const val METAL_CODE_MIN = 230
    const val POROSITY_BLUE_MAX = 64
    private const val SUBSURFACE_RANGE = (255 - POROSITY_BLUE_MAX - 1).toFloat()

    internal fun emissionStrength(alpha: Int): Float =
        if (alpha == EMISSION_UNMAPPED) 0f else alpha / EMISSION_AUTHORED_MAX.toFloat()

    internal fun subsurface(metallic: Boolean, blue: Int): Float =
        if (!metallic && blue > POROSITY_BLUE_MAX) (blue - POROSITY_BLUE_MAX - 1) / SUBSURFACE_RANGE else 0f

    internal fun packNormalAoArgb(normalArgb: Int): Int {
        val nr = normalArgb ushr 16 and 255
        val ng = normalArgb ushr 8 and 255
        val nx = nr / 127.5f - 1f
        val ny = 1f - ng / 127.5f
        val r2 = nx * nx + ny * ny
        val r = if (r2 <= 1f) nr else ((nx / sqrt(r2) * 0.5f + 0.5f).coerceIn(0f, 1f) * 255f).roundToInt()
        val g = if (r2 <= 1f) 255 - ng else ((ny / sqrt(r2) * 0.5f + 0.5f).coerceIn(0f, 1f) * 255f).roundToInt()
        return argb(normalArgb and 255, r, g, normalArgb ushr 24)
    }

    internal fun packMaterialArgb(specArgb: Int, hasSpec: Boolean): Int {
        if (!hasSpec) return argb((DEFAULT_POROSITY * 63f).roundToInt() or POROSITY_KIND_FLAG, 255, 0, DEFAULT_DIELECTRIC_CODE)
        val sr = specArgb ushr 16 and 255
        val sg = specArgb ushr 8 and 255
        val sb = specArgb and 255
        val sa = specArgb ushr 24
        val metallic = sg >= METAL_CODE_MIN
        val porosityKind = metallic || sb <= POROSITY_BLUE_MAX
        val extra = if (porosityKind) (if (!metallic) sb / POROSITY_BLUE_MAX.toFloat() else 0f) else subsurface(metallic, sb)
        val packed = (extra.coerceIn(0f, 1f) * 63f).roundToInt() or (if (porosityKind) POROSITY_KIND_FLAG else 0)
        return argb(packed, 255 - sr, if (sa == EMISSION_UNMAPPED) 0 else sa, sg)
    }
}

internal val DEFAULT_NORMAL_AO = argb(255, FLAT_NORMAL, FLAT_NORMAL, 255)
internal val DEFAULT_MATERIAL = LabPbrAdapter.packMaterialArgb(0, hasSpec = false)
internal val DEFAULT_UNMAPPED_MATERIAL = unmappedEmissionPixel(DEFAULT_MATERIAL)

internal enum class MaterialMips { LINEAR, NORMAL_AO }

private fun packDominantExtra(counts: IntArray, sums: IntArray, tieOrder: IntArray): Int {
    var best = tieOrder[0]
    for (i in 1..<tieOrder.size) if (counts[tieOrder[i]] > counts[best]) best = tieOrder[i]
    return (best shl 6) or (sums[best].toFloat() / counts[best]).roundToInt()
}

private fun rmsByte(sumSq: Long, count: Int): Int = sqrt(sumSq.toDouble() / count).roundToInt().coerceIn(0, 255)

private fun tallyMaterial(m: Int, counts: IntArray, sums: IntArray): Long {
    val r = m ushr 16 and 255
    val p = m ushr 24 and 255
    val k = p ushr 6 and 3
    counts[k]++; sums[k] += p and 63
    return r.toLong() * r
}

internal fun materialMipPixel(pixels: IntArray, kind: MaterialMips): Int {
    val count = pixels.size
    if (kind == MaterialMips.LINEAR) {
        var roughSq = 0L
        var followsLevel = 0
        var emSum = 0
        val counts = IntArray(4)
        val sums = IntArray(4)
        for (px in pixels) {
            roughSq += tallyMaterial(px, counts, sums)
            val em = px ushr 8 and 255
            if (em == EMISSION_UNMAPPED) followsLevel++ else emSum += em
        }
        val emission = when {
            followsLevel * 2 > count -> EMISSION_UNMAPPED
            followsLevel > 0 -> 0
            else -> (emSum.toFloat() / count).roundToInt()
        }
        var bestMetal = pixels[0] and 255
        var bestCount = 0
        for (i in pixels.indices) {
            val v = pixels[i] and 255
            var c = 0
            for (j in pixels.indices) if ((pixels[j] and 255) == v) c++
            if (c > bestCount) {
                bestMetal = v; bestCount = c
            }
        }
        return argb(packDominantExtra(counts, sums, intArrayOf(2, 3, 1, 0)), rmsByte(roughSq, count), emission, bestMetal)
    }
    var nx = 0.0
    var ny = 0.0
    var nz = 0.0
    var ao = 0
    var h = 0
    for (px in pixels) {
        val x = (px ushr 16 and 255) / 127.5 - 1.0
        val y = (px ushr 8 and 255) / 127.5 - 1.0
        nx += x; ny += y; nz += sqrt((1.0 - x * x - y * y).coerceAtLeast(0.0))
        ao += px ushr 24 and 255; h += px and 255
    }
    val len = sqrt(nx * nx + ny * ny + nz * nz)
    val r = if (len > 1e-6) ((nx / len * 0.5 + 0.5).coerceIn(0.0, 1.0) * 255.0).roundToInt() else FLAT_NORMAL
    val g = if (len > 1e-6) ((ny / len * 0.5 + 0.5).coerceIn(0.0, 1.0) * 255.0).roundToInt() else FLAT_NORMAL
    return argb((ao.toFloat() / count).roundToInt(), r, g, (h.toFloat() / count).roundToInt())
}

internal fun neutralizeTransparentTexels(
    normalAo: IntArray,
    material: IntArray,
    baseArgb: IntArray,
    pixelCount: Int = baseArgb.size,
) {
    if ((0..<pixelCount).none { baseArgb[it] ushr 24 == 0 }) return
    var visible = 0
    var ao = 0
    var h = 0
    var roughSq = 0L
    val counts = IntArray(4)
    val sums = IntArray(4)
    val metals = IntArray(256)
    for (i in 0..<pixelCount) {
        if (baseArgb[i] ushr 24 == 0) continue
        visible++; ao += normalAo[i] ushr 24 and 255; h += normalAo[i] and 255
        roughSq += tallyMaterial(material[i], counts, sums); metals[material[i] and 255]++
    }
    if (visible == 0) return
    val bestMetal = (1..<256).maxByOrNull { metals[it] }?.takeIf { metals[it] > metals[0] } ?: 0
    val nPx = argb((ao.toFloat() / visible).roundToInt(), FLAT_NORMAL, FLAT_NORMAL, (h.toFloat() / visible).roundToInt())
    val mPx = argb(packDominantExtra(counts, sums, intArrayOf(0, 1, 2, 3)), rmsByte(roughSq, visible), 0, bestMetal)
    for (i in 0..<pixelCount) if (baseArgb[i] ushr 24 == 0) {
        normalAo[i] = nPx; material[i] = mPx
    }
}

internal fun centerWaterNormalFrames(pixels: IntArray, imageWidth: Int, imageHeight: Int, frameWidth: Int, frameHeight: Int) {
    val cols = imageWidth / frameWidth
    val framePixels = frameWidth * frameHeight
    for (frame in 0..<cols * (imageHeight / frameHeight)) {
        val fx = frame % cols * frameWidth
        val fy = frame / cols * frameHeight
        var meanX = 0.0
        var meanY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val px = pixels[y * imageWidth + x]; meanX += px ushr 16 and 255; meanY += px ushr 8 and 255
        }
        meanX /= framePixels; meanY /= framePixels
        var r2 = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val px = pixels[y * imageWidth + x]
            val dx = (px ushr 16 and 255) - meanX
            val dy = (px ushr 8 and 255) - meanY
            r2 = maxOf(r2, dx * dx + dy * dy)
        }
        val flat = r2 < 1.0
        val scale = if (!flat && r2 > WATER_MAX_RADIUS * WATER_MAX_RADIUS) WATER_MAX_RADIUS / sqrt(r2) else 1.0
        var errX = 0.0
        var errY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val idx = y * imageWidth + x
            val px = pixels[idx]
            val r = if (flat) FLAT_NORMAL else (127.5 + ((px ushr 16 and 255) - meanX) * scale + errX).let { v ->
                v.roundToInt().also { errX = v - it }
            }
            val g = if (flat) FLAT_NORMAL else (127.5 + ((px ushr 8 and 255) - meanY) * scale + errY).let { v ->
                v.roundToInt().also { errY = v - it }
            }
            pixels[idx] = (px and 0xFF0000FF.toInt()) or (r shl 16) or (g shl 8)
        }
    }
}

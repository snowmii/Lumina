package me.snowmii.lumina.engine.material.labpbr

import com.mojang.blaze3d.platform.NativeImage
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class MaterialMips { LINEAR, NORMAL_AO }

internal fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b
internal fun unitToByte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()

internal fun materialMipPixel(pixels: IntArray, kind: MaterialMips): Int {
    fun average(shift: Int) = pixels.sumOf { it ushr shift and 255 }.div(pixels.size.toFloat()).roundToInt()
    if (kind == MaterialMips.LINEAR) {
        val roughnessSquared = pixels.sumOf {
            val roughness = it ushr 16 and 255
            (roughness * roughness).toLong()
        }
        val followsLevel = pixels.count { (it ushr 8 and 255) == EMISSION_UNMAPPED }
        val emission = when {
            followsLevel * 2 > pixels.size -> EMISSION_UNMAPPED
            followsLevel > 0 -> 0
            else -> pixels.sumOf { it ushr 8 and 255 }.div(pixels.size.toFloat()).roundToInt()
        }
        return argb(
            mergePackedProperties(pixels, 24),
            meanRoughnessByte(roughnessSquared, pixels.size),
            emission,
            mergeMetalCodes(pixels, 0),
        )
    }
    var x = 0f
    var y = 0f
    var z = 0f
    for (pixel in pixels) {
        val nx = (pixel ushr 16 and 255) / 127.5f - 1f
        val ny = (pixel ushr 8 and 255) / 127.5f - 1f
        x += nx
        y += ny
        z += sqrt((1f - nx * nx - ny * ny).coerceAtLeast(0f))
    }
    val length = sqrt(x * x + y * y + z * z)
    if (length > 1e-8f) {
        x /= length
        y /= length
    } else {
        x = 0f
        y = 0f
    }
    return argb(average(24), unitToByte(x * 0.5f + 0.5f), unitToByte(y * 0.5f + 0.5f), average(0))
}

private fun meanRoughnessByte(sumSquared: Long, count: Int): Int =
    if (sumSquared == 0L) 0 else sqrt(sumSquared.toDouble() / count).roundToInt().coerceAtLeast(1)

/**
 * Metal codes are lookup keys (230-237 metals, 238+ base colour), not quantities: averaging them makes gold beside
 * stone a bright dielectric and metals beside 255 wrong metals. Codes below METAL_CODE_MIN are real F0s and average; otherwise
 * the most frequent code wins, and the first one on a tie.
 */
internal fun mergeMetalCodes(codes: IntArray): Int = mergeMetalCodes(codes, 0)

private fun mergeMetalCodes(pixels: IntArray, shift: Int): Int {
    var sum = 0
    for (pixel in pixels) {
        val code = pixel ushr shift and 255
        if (code >= LabPbr13Adapter.METAL_CODE_MIN) {
            sum = -1
            break
        }
        sum += code
    }
    if (sum >= 0) return (sum.toFloat() / pixels.size).roundToInt()
    var best = pixels[0] ushr shift and 255
    var bestCount = 0
    for (i in pixels.indices) {
        val candidate = pixels[i] ushr shift and 255
        var count = 0
        for (j in pixels.indices) {
            if ((pixels[j] ushr shift and 255) == candidate) count++
        }
        if (count > bestCount) {
            best = candidate
            bestCount = count
        }
    }
    return best
}

private const val PACKED_KIND_COUNT = 4
private const val PACKED_VALUE_MASK = 63
private const val FLAT_NORMAL_BYTE = 128
private const val WATER_NORMAL_MAX_RADIUS = 126.0

private class PackedPropertyAccumulator {
    private val counts = IntArray(PACKED_KIND_COUNT)
    private val sums = IntArray(PACKED_KIND_COUNT)

    fun add(packedByte: Int) {
        val kind = packedByte ushr 6 and (PACKED_KIND_COUNT - 1)
        counts[kind]++
        sums[kind] += packedByte and PACKED_VALUE_MASK
    }

    fun resolve(): Int {
        var bestKind = 0
        for (kind in 1..<PACKED_KIND_COUNT) {
            if (counts[kind] > counts[bestKind]) bestKind = kind
        }
        return (bestKind shl 6) or (sums[bestKind].toFloat() / counts[bestKind]).roundToInt()
    }
}

private fun mergePackedProperties(pixels: IntArray, shift: Int): Int {
    val accumulator = PackedPropertyAccumulator()
    for (pixel in pixels) accumulator.add(pixel ushr shift and 255)
    return accumulator.resolve()
}

internal fun downsampleSpecularPixel(pixels: IntArray): Int {
    val metal = mergeMetalCodes(pixels, 8)
    var roughnessSquared = 0L
    var emissionSum = 0f
    var porosityCount = 0
    var porositySum = 0L
    var subsurfaceSum = 0L
    for (pixel in pixels) {
        val roughness = 255 - (pixel ushr 16 and 255)
        roughnessSquared += roughness * roughness
        val alpha = pixel ushr 24 and 255
        emissionSum += LabPbr13Adapter.emissionStrength(alpha)
        val blue = pixel and 255
        if (blue <= LabPbr13Adapter.POROSITY_BLUE_MAX) {
            porosityCount++
            porositySum += blue
        } else {
            subsurfaceSum += blue
        }
    }
    val subsurfaceCount = pixels.size - porosityCount
    val blue = if (porosityCount >= subsurfaceCount) {
        (porositySum.toDouble() / porosityCount).roundToInt()
    } else {
        (subsurfaceSum.toDouble() / subsurfaceCount).roundToInt()
    }
    val smoothness = 255 - meanRoughnessByte(roughnessSquared, pixels.size)
    val avgEmission = emissionSum / pixels.size
    val emissionAlpha = if (avgEmission <= 0f) {
        EMISSION_UNMAPPED
    } else {
        encodeEmissionByte(avgEmission).coerceIn(1, EMISSION_AUTHORED_MAX)
    }
    return emissionAlpha shl 24 or (smoothness shl 16) or (metal shl 8) or blue
}

internal fun neutralizeTransparentTexels(
    normalAo: IntArray, material: IntArray, baseArgb: IntArray, pixelCount: Int = baseArgb.size,
) {
    var visible = 0
    var ao = 0
    var height = 0
    var roughnessSquared = 0L
    val packedAccumulator = PackedPropertyAccumulator()
    val metals = IntArray(256)
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 == 0) continue
        visible++
        ao += normalAo[index] ushr 24 and 255
        height += normalAo[index] and 255
        val mat = material[index]
        val roughness = mat ushr 16 and 255
        roughnessSquared += roughness * roughness
        packedAccumulator.add(mat ushr 24 and 255)
        metals[mat and 255]++
    }
    if (visible == 0 || visible == pixelCount) return
    fun mean(sum: Int) = (sum.toFloat() / visible).roundToInt()
    var bestMetal = 0
    for (value in 1..<256) if (metals[value] > metals[bestMetal]) bestMetal = value
    val packed = packedAccumulator.resolve()
    val normalPixel = (mean(ao) shl 24) or (FLAT_NORMAL_BYTE shl 16) or (FLAT_NORMAL_BYTE shl 8) or mean(height)
    val materialPixel = (packed shl 24) or (meanRoughnessByte(roughnessSquared, visible) shl 16) or bestMetal
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 != 0) continue
        normalAo[index] = normalPixel
        material[index] = materialPixel
    }
}

internal fun centerWaterNormalFrames(image: NativeImage, frameWidth: Int, frameHeight: Int) {
    val columns = image.width / frameWidth
    for (frame in 0..<columns * (image.height / frameHeight)) {
        val fx = frame % columns * frameWidth
        val fy = frame / columns * frameHeight
        var meanX = 0.0
        var meanY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            meanX += pixel ushr 16 and 255
            meanY += pixel ushr 8 and 255
        }
        meanX /= frameWidth * frameHeight
        meanY /= frameWidth * frameHeight
        var radiusSquared = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            val nx = (pixel ushr 16 and 255) - meanX
            val ny = (pixel ushr 8 and 255) - meanY
            radiusSquared = maxOf(radiusSquared, nx * nx + ny * ny)
        }
        if (radiusSquared < 1.0) {
            for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
                val pixel = image.getPixel(x, y)
                image.setPixel(x, y, (pixel and 0xFF0000FF.toInt()) or (FLAT_NORMAL_BYTE shl 16) or (FLAT_NORMAL_BYTE shl 8))
            }
            continue
        }
        val scale = if (radiusSquared > WATER_NORMAL_MAX_RADIUS * WATER_NORMAL_MAX_RADIUS) {
            WATER_NORMAL_MAX_RADIUS / sqrt(radiusSquared)
        } else {
            1.0
        }
        var errorX = 0.0
        var errorY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            val nx = 127.5 + ((pixel ushr 16 and 255) - meanX) * scale + errorX
            val ny = 127.5 + ((pixel ushr 8 and 255) - meanY) * scale + errorY
            val r = nx.roundToInt()
            val g = ny.roundToInt()
            errorX = nx - r
            errorY = ny - g
            image.setPixel(x, y, (pixel and 0xFF0000FF.toInt()) or (r shl 16) or (g shl 8))
        }
    }
}

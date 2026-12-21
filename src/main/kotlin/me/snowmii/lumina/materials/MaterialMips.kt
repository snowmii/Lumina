package me.snowmii.lumina.materials

import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class MaterialMips { LINEAR, NORMAL_AO }

internal fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
private fun unitToByte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()

internal fun materialMipPixel(pixels: IntArray, kind: MaterialMips): Int {
    val count = pixels.size
    if (kind == MaterialMips.LINEAR) {
        var roughnessSquared = 0L
        var followsLevel = 0
        var emissionSum = 0
        var c0 = 0
        var c1 = 0
        var c2 = 0
        var c3 = 0
        var s0 = 0
        var s1 = 0
        var s2 = 0
        var s3 = 0
        for (pixel in pixels) {
            val roughness = pixel ushr 16 and 255
            roughnessSquared += (roughness * roughness).toLong()
            val em = pixel ushr 8 and 255
            if (em == EMISSION_UNMAPPED) followsLevel++ else emissionSum += em
            val packed = pixel ushr 24 and 255
            val v = packed and PACKED_VALUE_MASK
            when (packed ushr 6) {
                0 -> {
                    c0++
                    s0 += v
                }
                1 -> {
                    c1++
                    s1 += v
                }
                2 -> {
                    c2++
                    s2 += v
                }
                else -> {
                    c3++
                    s3 += v
                }
            }
        }
        val emission = when {
            followsLevel * 2 > count -> EMISSION_UNMAPPED
            followsLevel > 0 -> 0
            else -> (emissionSum.toFloat() / count).roundToInt()
        }
        var bestKind = 2
        var bestCount = c2
        var bestSum = s2
        if (c3 > bestCount) {
            bestKind = 3
            bestCount = c3
            bestSum = s3
        }
        if (c1 > bestCount) {
            bestKind = 1
            bestCount = c1
            bestSum = s1
        }
        if (c0 > bestCount) {
            bestKind = 0
            bestCount = c0
            bestSum = s0
        }
        val packed = (bestKind shl 6) or (bestSum.toFloat() / bestCount).roundToInt()
        return argb(packed, meanRoughnessByte(roughnessSquared, count), emission, mergeMetalCodes(pixels, 0))
    }
    var x = 0f
    var y = 0f
    var z = 0f
    var ao = 0
    var height = 0
    for (pixel in pixels) {
        ao += pixel ushr 24 and 255
        height += pixel and 255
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
    val inv = 1f / count
    return argb((ao * inv).roundToInt(), unitToByte(x * 0.5f + 0.5f), unitToByte(y * 0.5f + 0.5f), (height * inv).roundToInt())
}

private fun meanRoughnessByte(sumSquared: Long, count: Int): Int =
    if (sumSquared == 0L) 0 else sqrt(sumSquared.toDouble() / count).roundToInt().coerceAtLeast(1)

/**
 * LabPBR metal codes (230..255) are lookup keys rather than quantities, so averaging them corrupts
 * material identity. Below [LabPbrAdapter.METAL_CODE_MIN] codes are real F0 values and average.
 */
internal fun mergeMetalCodes(pixels: IntArray, shift: Int = 0): Int {
    var sum = 0
    for (pixel in pixels) {
        val code = pixel ushr shift and 255
        if (code >= LabPbrAdapter.METAL_CODE_MIN) {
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

internal fun neutralizeTransparentTexels(
    normalAo: IntArray, material: IntArray, baseArgb: IntArray, pixelCount: Int = baseArgb.size,
) {
    var hasTransparent = false
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 == 0) {
            hasTransparent = true
            break
        }
    }
    if (!hasTransparent) return
    var visible = 0
    var ao = 0
    var height = 0
    var roughnessSquared = 0L
    val packedCounts = IntArray(PACKED_KIND_COUNT)
    val packedSums = IntArray(PACKED_KIND_COUNT)
    val metals = IntArray(256)
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 == 0) continue
        visible++
        ao += normalAo[index] ushr 24 and 255
        height += normalAo[index] and 255
        val mat = material[index]
        val roughness = mat ushr 16 and 255
        roughnessSquared += roughness * roughness
        val packedByte = mat ushr 24 and 255
        val kind = packedByte ushr 6 and (PACKED_KIND_COUNT - 1)
        packedCounts[kind]++
        packedSums[kind] += packedByte and PACKED_VALUE_MASK
        metals[mat and 255]++
    }
    if (visible == 0) return
    fun mean(sum: Int) = (sum.toFloat() / visible).roundToInt()
    var bestMetal = 0
    for (value in 1..<256) if (metals[value] > metals[bestMetal]) bestMetal = value
    var bestKind = 0
    for (kind in 1..<PACKED_KIND_COUNT) if (packedCounts[kind] > packedCounts[bestKind]) bestKind = kind
    val packed = (bestKind shl 6) or (packedSums[bestKind].toFloat() / packedCounts[bestKind]).roundToInt()
    val normalPixel = (mean(ao) shl 24) or (FLAT_NORMAL_BYTE shl 16) or (FLAT_NORMAL_BYTE shl 8) or mean(height)
    val materialPixel = (packed shl 24) or (meanRoughnessByte(roughnessSquared, visible) shl 16) or bestMetal
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 != 0) continue
        normalAo[index] = normalPixel
        material[index] = materialPixel
    }
}

internal fun centerWaterNormalFrames(
    pixels: IntArray, imageWidth: Int, imageHeight: Int, frameWidth: Int, frameHeight: Int,
) {
    val columns = imageWidth / frameWidth
    for (frame in 0..<columns * (imageHeight / frameHeight)) {
        val fx = frame % columns * frameWidth
        val fy = frame / columns * frameHeight
        var meanX = 0.0
        var meanY = 0.0
        for (y in fy..<fy + frameHeight) {
            val row = y * imageWidth
            for (x in fx..<fx + frameWidth) {
                val pixel = pixels[row + x]
                meanX += pixel ushr 16 and 255
                meanY += pixel ushr 8 and 255
            }
        }
        meanX /= frameWidth * frameHeight
        meanY /= frameWidth * frameHeight
        var radiusSquared = 0.0
        for (y in fy..<fy + frameHeight) {
            val row = y * imageWidth
            for (x in fx..<fx + frameWidth) {
                val pixel = pixels[row + x]
                val nx = (pixel ushr 16 and 255) - meanX
                val ny = (pixel ushr 8 and 255) - meanY
                radiusSquared = maxOf(radiusSquared, nx * nx + ny * ny)
            }
        }
        if (radiusSquared < 1.0) {
            for (y in fy..<fy + frameHeight) {
                val row = y * imageWidth
                for (x in fx..<fx + frameWidth) {
                    val pixel = pixels[row + x]
                    pixels[row + x] = (pixel and 0xFF0000FF.toInt()) or (FLAT_NORMAL_BYTE shl 16) or (FLAT_NORMAL_BYTE shl 8)
                }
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
        for (y in fy..<fy + frameHeight) {
            val row = y * imageWidth
            for (x in fx..<fx + frameWidth) {
                val pixel = pixels[row + x]
                val nx = 127.5 + ((pixel ushr 16 and 255) - meanX) * scale + errorX
                val ny = 127.5 + ((pixel ushr 8 and 255) - meanY) * scale + errorY
                val r = nx.roundToInt()
                val g = ny.roundToInt()
                errorX = nx - r
                errorY = ny - g
                pixels[row + x] = (pixel and 0xFF0000FF.toInt()) or (r shl 16) or (g shl 8)
            }
        }
    }
}

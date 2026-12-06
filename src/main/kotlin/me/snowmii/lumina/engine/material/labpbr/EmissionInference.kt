package me.snowmii.lumina.engine.material.labpbr

import kotlin.math.abs

private const val DIFF_CHANNEL_THRESHOLD = 24
private const val SOUL_LUMINANCE_TOLERANCE = 1.0
private const val REC709_R = 0.2126
private const val REC709_G = 0.7152
private const val REC709_B = 0.0722

private fun luminance(argb: Int): Double =
    REC709_R * (argb shr 16 and 255) + REC709_G * (argb shr 8 and 255) + REC709_B * (argb and 255)

internal data class EmissionCounterpart(val path: String, val unlit: Boolean)

internal fun emissionCounterparts(path: String): List<EmissionCounterpart> = buildList(3) {
    when {
        path.endsWith("_lit") -> add(EmissionCounterpart(path.removeSuffix("_lit"), unlit = true))
        path.endsWith("_on") -> {
            val stem = path.removeSuffix("_on")
            add(EmissionCounterpart(stem, unlit = true))
            add(EmissionCounterpart("${stem}_off", unlit = true))
        }
        path.endsWith("_active") -> add(EmissionCounterpart(path.removeSuffix("_active") + "_inactive", unlit = true))
        path.endsWith("_awake") -> {
            val stem = path.removeSuffix("_awake")
            add(EmissionCounterpart("${stem}_dormant", unlit = true))
            add(EmissionCounterpart(stem, unlit = true))
        }
        else -> add(EmissionCounterpart("${path}_off", unlit = true))
    }
    val slash = path.lastIndexOf('/')
    val dir = if (slash >= 0) path.substring(0, slash + 1) else ""
    val name = if (slash >= 0) path.substring(slash + 1) else path
    val soulVariant = if (name.startsWith("soul_")) dir + name.removePrefix("soul_") else "${dir}soul_$name"
    add(EmissionCounterpart(soulVariant, unlit = false))
}

internal fun inferDiffEmissionMask(
    litArgb: IntArray,
    counterpartArgb: IntArray,
    pixelCount: Int = litArgb.size,
    unlit: Boolean = true,
): FloatArray? {
    val mask = FloatArray(pixelCount)
    var visible = 0
    var emissive = 0
    var counterpartTransparentOnLit = 0
    var emissiveLum = 0.0
    var unchangedLum = 0.0
    var maxEmissiveLum = 0.0
    for (index in 0..<pixelCount) {
        val lit = litArgb[index]
        if (lit ushr 24 == 0) continue
        visible++
        val other = counterpartArgb[index]
        val otherTransparent = other ushr 24 == 0
        if (otherTransparent) counterpartTransparentOnLit++
        val lr = lit shr 16 and 255
        val lg = lit shr 8 and 255
        val lb = lit and 255
        val or = other shr 16 and 255
        val og = other shr 8 and 255
        val ob = other and 255
        val delta = if (unlit) {
            maxOf(0, lr - or) + maxOf(0, lg - og) + maxOf(0, lb - ob)
        } else {
            abs(lr - or) + abs(lg - og) + abs(lb - ob)
        }
        val lum = luminance(lit)
        if (otherTransparent || delta > DIFF_CHANNEL_THRESHOLD) {
            mask[index] = 1f
            emissive++
            emissiveLum += lum
            if (lum > maxEmissiveLum) maxEmissiveLum = lum
        } else {
            unchangedLum += lum
        }
    }
    if (visible == 0 || emissive == 0 || emissive == visible) return null
    if (visible == pixelCount && counterpartTransparentOnLit > 0) return null
    if (!unlit) {
        for (index in 0..<pixelCount) {
            if (mask[index] != 0f) continue
            val lit = litArgb[index]
            if (lit ushr 24 == 0) continue
            val lum = luminance(lit)
            if (lum >= maxEmissiveLum - SOUL_LUMINANCE_TOLERANCE) {
                mask[index] = 1f
                emissive++
                emissiveLum += lum
                unchangedLum -= lum
            }
        }
        if (emissive == visible) return null
        if (emissiveLum / emissive <= unchangedLum / (visible - emissive)) return null
    }
    return mask
}

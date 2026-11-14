package me.snowmii.lumina

import kotlin.math.log2

internal fun rasterMipBias(enabled: Boolean, upscaling: Boolean, renderWidth: Int, displayWidth: Int): Float {
    if (!enabled || !upscaling || renderWidth <= 0 || displayWidth <= 0 || renderWidth > displayWidth) return 0f
    return (log2(renderWidth.toDouble() / displayWidth) - 1.0).toFloat()
}

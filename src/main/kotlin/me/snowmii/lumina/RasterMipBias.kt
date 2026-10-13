package me.snowmii.lumina

import kotlin.math.log2

/**
 * NVIDIA's raster texture bias, log2(render / display) - 1, whenever DLSS reconstructs the frame (DLAA included:
 * -1); ray hits have no raster footprint and keep their explicit LOD.
 */
internal fun rasterMipBias(enabled: Boolean, upscaling: Boolean, renderWidth: Int, displayWidth: Int): Float {
    if (!enabled || !upscaling || renderWidth <= 0 || displayWidth <= 0 || renderWidth > displayWidth) return 0f
    return (log2(renderWidth.toDouble() / displayWidth) - 1.0).toFloat()
}

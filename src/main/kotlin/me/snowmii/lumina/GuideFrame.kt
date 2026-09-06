package me.snowmii.lumina

import com.mojang.renderpearl.api.textures.GpuTextureView

/** Lighting targets consumed by optional DLSS ray reconstruction. */
data class GuideFrame(
    val width: Int,
    val height: Int,
    val noisyColor: GpuTextureView,
    val diffuseAlbedo: GpuTextureView,
    val specularAlbedo: GpuTextureView,
    val normalRoughness: GpuTextureView,
    val specularHitDistance: GpuTextureView,
    val resetHistory: Boolean = false,
)

/** Backward-compatibility alias. */
typealias LuminaGuideFrame = GuideFrame

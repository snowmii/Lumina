package me.snowmii.lumina

import com.mojang.renderpearl.api.textures.GpuTextureView

/**
 * DLSS-RR guide set — also the standard lighting targets when RR is off.
 *
 * Order matches [me.snowmii.dlss.api.rayReconstructionGuidesOf]:
 * noisy color, diffuse albedo, specular albedo, normal/roughness, specular hit distance.
 *
 * Depth / motion / jitter stay with mc-dlss. Unused specular channels may be a cleared placeholder.
 */
data class LuminaGuideFrame(
	val width: Int,
	val height: Int,
	val noisyColor: GpuTextureView,
	val diffuseAlbedo: GpuTextureView,
	val specularAlbedo: GpuTextureView,
	val normalRoughness: GpuTextureView,
	val specularHitDistance: GpuTextureView,
)

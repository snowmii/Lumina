package me.snowmii.lumina

import com.mojang.renderpearl.api.textures.GpuTextureView

/**
 * One frame of DLSS-RR guide buffers owned by Lumina.
 *
 * Contract: [docs/rr-guides.md]. Depth, motion, and jitter stay with mc-dlss.
 */
data class LuminaGuideFrame(
	val width: Int,
	val height: Int,
	val diffuseAlbedo: GpuTextureView,
	val specularAlbedo: GpuTextureView,
	val normalRoughness: GpuTextureView,
	val noisyColor: GpuTextureView,
	val specularHitDistance: GpuTextureView,
)

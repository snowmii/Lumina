package me.snowmii.lumina

import com.mojang.renderpearl.api.textures.GpuTextureView

data class GuideFrame(
    val width: Int,
    val height: Int,
    val noisyColor: GpuTextureView,
    val resetHistory: Boolean = false,
    val directGuides: Any? = null,
)

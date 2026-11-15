package me.snowmii.lumina.vk

import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanConst
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView

@JvmRecord
data class ImageBinding(
    val view: Long,
    val image: Long,
    val format: Int,
)

fun imageBindingOf(view: GpuTextureView?): ImageBinding? {
    val vulkan = view as? VulkanGpuTextureView ?: return null
    return ImageBinding(vulkan.vkImageView(), vulkan.texture().vkImage(), VulkanConst.toVk(vulkan.texture().format))
}

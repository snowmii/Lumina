package me.snowmii.lumina.frame

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import me.snowmii.lumina.vk.device.ImageBinding
import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.commands.drawFullscreenDepth
import me.snowmii.lumina.vk.device.imageBindingOf
import org.lwjgl.vulkan.VK10

private const val SETTINGS_BYTES = 4 * Float.SIZE_BYTES

internal fun copyTracedDepth(
    context: VulkanContext,
    traced: ImageBinding,
    target: GpuTextureView,
    jitterUvX: Float = 0f,
    jitterUvY: Float = 0f,
): Boolean {
    val depth = imageBindingOf(target) ?: return false
    if (depth.format != VK10.VK_FORMAT_D32_SFLOAT || target.isClosed) return false
    val compiled = RenderSystem.getCompiledPipeline(Pipelines.OVERLAY_DEPTH) as? FrontendRenderPipeline ?: return false
    val pipeline = compiled.backendRenderPipeline() as? VulkanRenderPipeline ?: return false
    val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST) as? VulkanGpuSampler ?: return false
    val textureBinding = pipeline.uniforms().indexOfFirst { it.name() == "DepthTexture" }
    val settingsBinding = pipeline.uniforms().indexOfFirst { it.name() == "LuminaOverlayDepthSettings" }
    if (textureBinding < 0 || settingsBinding < 0) return false
    val width = target.getWidth(0)
    val height = target.getHeight(0)
    context.drawFullscreenDepth(
        depth.view, traced.view, width, height, pipeline, sampler, textureBinding, settingsBinding,
    ) { stack ->
        val settings = Std140Builder.onStack(stack, SETTINGS_BYTES)
            .putVec4(jitterUvX, jitterUvY, 0f, 0f)
            .get()
        context.uploadTransient(settings, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM)
    }
    return true
}

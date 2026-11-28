package me.snowmii.lumina.frame

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.imageBindingOf
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRDynamicRendering
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VK10 as VK
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkRect2D
import org.lwjgl.vulkan.VkRenderingAttachmentInfo
import org.lwjgl.vulkan.VkRenderingInfo
import org.lwjgl.vulkan.VkViewport
import org.lwjgl.vulkan.VkWriteDescriptorSet

private const val DEPTH_STAGES = VK.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
private const val DEPTH_WRITE = VK.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
private const val SETTINGS_BYTES = 4 * Float.SIZE_BYTES

internal fun copyTracedDepth(
    context: VulkanContext,
    traced: ImageBinding,
    target: GpuTextureView,
    jitterUvX: Float = 0f,
    jitterUvY: Float = 0f,
): Boolean {
    val depth = imageBindingOf(target) ?: return false
    if (depth.format != VK.VK_FORMAT_D32_SFLOAT || target.isClosed) return false
    val compiled = RenderSystem.getCompiledPipeline(Pipelines.OVERLAY_DEPTH) as? FrontendRenderPipeline ?: return false
    val pipeline = compiled.backendRenderPipeline() as? VulkanRenderPipeline ?: return false
    val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST) as? VulkanGpuSampler ?: return false
    val textureBinding = pipeline.uniforms().indexOfFirst { it.name() == "DepthTexture" }
    val settingsBinding = pipeline.uniforms().indexOfFirst { it.name() == "LuminaOverlayDepthSettings" }
    if (textureBinding < 0 || settingsBinding < 0) return false
    val width = target.getWidth(0)
    val height = target.getHeight(0)
    val command = context.allocateRecordingCommandBuffer()
    GpuBarriers.memory(command,
        VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or
            VK.VK_PIPELINE_STAGE_TRANSFER_BIT or DEPTH_STAGES,
        VK.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or DEPTH_STAGES,
        VK.VK_ACCESS_SHADER_WRITE_BIT or VK.VK_ACCESS_TRANSFER_WRITE_BIT or DEPTH_WRITE,
        VK.VK_ACCESS_SHADER_READ_BIT or DEPTH_WRITE)
    MemoryStack.stackPush().use { stack ->
        val settingsBuffer = Std140Builder.onStack(stack, SETTINGS_BYTES)
            .putVec4(jitterUvX, jitterUvY, 0f, 0f)
            .get()
        val settingsSlice = context.uploadTransient(
            settingsBuffer, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM,
        )
        val attachment = VkRenderingAttachmentInfo.calloc(stack)
            .sType(VK13.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
            .imageView(depth.view).imageLayout(VK.VK_IMAGE_LAYOUT_GENERAL)
            .loadOp(VK.VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK.VK_ATTACHMENT_STORE_OP_STORE)
        val rendering = VkRenderingInfo.calloc(stack).sType(VK13.VK_STRUCTURE_TYPE_RENDERING_INFO)
            .layerCount(1).pDepthAttachment(attachment)
        rendering.renderArea().extent().set(width, height)
        KHRDynamicRendering.vkCmdBeginRenderingKHR(command, rendering)
        val viewport = VkViewport.calloc(1, stack).width(width.toFloat()).height(height.toFloat()).maxDepth(1f)
        val scissor = VkRect2D.calloc(1, stack)
        scissor[0].extent().set(width, height)
        VK.vkCmdSetViewport(command, 0, viewport)
        VK.vkCmdSetScissor(command, 0, scissor)
        VK.vkCmdBindPipeline(command, VK.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.withDepthPipeline())
        val image = VkDescriptorImageInfo.calloc(1, stack)
            .sampler(sampler.vkSampler()).imageView(traced.view).imageLayout(VK.VK_IMAGE_LAYOUT_GENERAL)
        val buffer = VkDescriptorBufferInfo.calloc(1, stack)
            .buffer(settingsSlice.buffer).offset(settingsSlice.offset).range(settingsSlice.size)
        val bindings = VkWriteDescriptorSet.calloc(2, stack)
        bindings[0].sType(VK.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
            .dstBinding(textureBinding).descriptorCount(1)
            .descriptorType(VK.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(image)
        bindings[1].sType(VK.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
            .dstBinding(settingsBinding).descriptorCount(1)
            .descriptorType(VK.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(buffer)
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, VK.VK_PIPELINE_BIND_POINT_GRAPHICS,
            pipeline.pipelineLayout(), 0, bindings)
        VK.vkCmdDraw(command, 3, 1, 0, 0)
        KHRDynamicRendering.vkCmdEndRenderingKHR(command)
    }
    GpuBarriers.memory(command, DEPTH_STAGES,
        DEPTH_STAGES or VK.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            VK.VK_PIPELINE_STAGE_TRANSFER_BIT,
        DEPTH_WRITE, VK.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT or DEPTH_WRITE or
            VK.VK_ACCESS_SHADER_READ_BIT or VK.VK_ACCESS_TRANSFER_READ_BIT or VK.VK_ACCESS_TRANSFER_WRITE_BIT)
    context.enqueueOnEngineEncoder(command)
    return true
}

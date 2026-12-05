package me.snowmii.lumina.vk.commands

import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline
import me.snowmii.lumina.vk.BufferSlice
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.uniformBuffer
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRDynamicRendering
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkRect2D
import org.lwjgl.vulkan.VkRenderingAttachmentInfo
import org.lwjgl.vulkan.VkRenderingInfo
import org.lwjgl.vulkan.VkViewport
import org.lwjgl.vulkan.VkWriteDescriptorSet
import org.lwjgl.vulkan.VK10 as VK

private const val DEPTH_STAGES = VK.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
private const val DEPTH_WRITE = VK.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
private const val FULLSCREEN_TRIANGLE_VERTICES = 3

internal inline fun VulkanContext.drawFullscreenDepth(
    depthView: Long,
    sampledView: Long,
    width: Int,
    height: Int,
    pipeline: VulkanRenderPipeline,
    sampler: VulkanGpuSampler,
    textureBinding: Int,
    settingsBinding: Int,
    uploadSettings: (MemoryStack) -> BufferSlice,
) {
    val command = allocateRecordingCommandBuffer()
    command.drawFullscreenDepth(
        depthView, sampledView, width, height, pipeline, sampler,
        textureBinding, settingsBinding, uploadSettings,
    )
    enqueueOnEngineEncoder(command)
}

private inline fun VkCommandBuffer.drawFullscreenDepth(
    depthView: Long,
    sampledView: Long,
    width: Int,
    height: Int,
    pipeline: VulkanRenderPipeline,
    sampler: VulkanGpuSampler,
    textureBinding: Int,
    settingsBinding: Int,
    uploadSettings: (MemoryStack) -> BufferSlice,
) {
    memoryBarrier(
        VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or
            VK.VK_PIPELINE_STAGE_TRANSFER_BIT or DEPTH_STAGES,
        VK.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or DEPTH_STAGES,
        VK.VK_ACCESS_SHADER_WRITE_BIT or VK.VK_ACCESS_TRANSFER_WRITE_BIT or DEPTH_WRITE,
        VK.VK_ACCESS_SHADER_READ_BIT or DEPTH_WRITE,
    )
    MemoryStack.stackPush().use { stack ->
        val settings = uploadSettings(stack)
        val attachment = VkRenderingAttachmentInfo.calloc(stack)
            .sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO_KHR)
            .imageView(depthView).imageLayout(VK.VK_IMAGE_LAYOUT_GENERAL)
            .loadOp(VK.VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK.VK_ATTACHMENT_STORE_OP_STORE)
        val rendering = VkRenderingInfo.calloc(stack).sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_INFO_KHR)
            .layerCount(1).pDepthAttachment(attachment)
        rendering.renderArea().extent().set(width, height)
        KHRDynamicRendering.vkCmdBeginRenderingKHR(this, rendering)
        val viewport = VkViewport.calloc(1, stack).width(width.toFloat()).height(height.toFloat()).maxDepth(1f)
        val scissor = VkRect2D.calloc(1, stack)
        scissor[0].extent().set(width, height)
        VK.vkCmdSetViewport(this, 0, viewport)
        VK.vkCmdSetScissor(this, 0, scissor)
        VK.vkCmdBindPipeline(this, VK.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.withDepthPipeline())
        val bindings = VkWriteDescriptorSet.calloc(2, stack)
        bindings[0].combinedImage(stack, textureBinding, sampledView, sampler.vkSampler())
        bindings[1].uniformBuffer(stack, settingsBinding, settings.buffer, settings.offset, settings.size)
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(
            this, VK.VK_PIPELINE_BIND_POINT_GRAPHICS,
            pipeline.pipelineLayout(), 0, bindings,
        )
        VK.vkCmdDraw(this, FULLSCREEN_TRIANGLE_VERTICES, 1, 0, 0)
        KHRDynamicRendering.vkCmdEndRenderingKHR(this)
    }
    memoryBarrier(
        DEPTH_STAGES,
        DEPTH_STAGES or VK.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            VK.VK_PIPELINE_STAGE_TRANSFER_BIT,
        DEPTH_WRITE,
        VK.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT or DEPTH_WRITE or
            VK.VK_ACCESS_SHADER_READ_BIT or VK.VK_ACCESS_TRANSFER_READ_BIT or VK.VK_ACCESS_TRANSFER_WRITE_BIT,
    )
}

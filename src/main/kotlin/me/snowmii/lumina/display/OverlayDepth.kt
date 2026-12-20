package me.snowmii.lumina.display

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.pipeline.BindGroupLayout
import com.mojang.renderpearl.api.pipeline.CompareOp
import com.mojang.renderpearl.api.pipeline.DepthStencilState
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.UniformType
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import me.snowmii.lumina.vk.BufferSlice
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.imageBindingOf
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.uniformBuffer
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.resources.Identifier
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

object OverlayDepth {
    private const val SETTINGS_BYTES = 4 * Float.SIZE_BYTES
    private const val DEPTH_STAGES = VK.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
    private const val DEPTH_WRITE = VK.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
    private const val FULLSCREEN_TRIANGLE_VERTICES = 3

    val pipeline: RenderPipeline by lazy {
        val inputs = BindGroupLayout.builder()
            .withUniform("DepthTexture", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("LuminaOverlayDepthSettings", UniformType.UNIFORM_BUFFER)
            .build()
        RenderPipelines.register(
            RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("lumina", "pipeline/overlay_depth"))
                .withVertexShader("core/screenquad")
                .withFragmentShader(Identifier.fromNamespaceAndPath("lumina", "overlay_depth"))
                .withBindGroupLayout(inputs)
                .withDepthStencilState(DepthStencilState(CompareOp.ALWAYS_PASS, true))
                .withCull(false)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .build(),
        )
    }

    fun copyTracedDepth(
        context: VulkanContext,
        traced: ImageBinding,
        target: GpuTextureView,
        jitterUvX: Float = 0f,
        jitterUvY: Float = 0f,
    ): Boolean {
        val depth = imageBindingOf(target) ?: return false
        if (depth.format != VK.VK_FORMAT_D32_SFLOAT || target.isClosed) return false
        val compiled = RenderSystem.getCompiledPipeline(pipeline) as? FrontendRenderPipeline ?: return false
        val backendPipeline = compiled.backendRenderPipeline() as? VulkanRenderPipeline ?: return false
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST) as? VulkanGpuSampler ?: return false
        val textureBinding = backendPipeline.uniforms().indexOfFirst { it.name() == "DepthTexture" }
        val settingsBinding = backendPipeline.uniforms().indexOfFirst { it.name() == "LuminaOverlayDepthSettings" }
        if (textureBinding < 0 || settingsBinding < 0) return false
        val width = target.getWidth(0)
        val height = target.getHeight(0)
        val command = context.allocateRecordingCommandBuffer()
        command.drawFullscreenDepth(
            depth.view, traced.view, width, height, backendPipeline, sampler, textureBinding, settingsBinding,
        ) { stack ->
            val settings = Std140Builder.onStack(stack, SETTINGS_BYTES)
                .putVec4(jitterUvX, jitterUvY, 0f, 0f)
                .get()
            context.uploadTransient(settings, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM)
        }
        context.enqueueOnEngineEncoder(command)
        return true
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
                .imageView(depthView)
                .imageLayout(VK.VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                .storeOp(VK.VK_ATTACHMENT_STORE_OP_STORE)
            val rendering = VkRenderingInfo.calloc(stack)
                .sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_INFO_KHR)
                .layerCount(1)
                .pDepthAttachment(attachment)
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
                this,
                VK.VK_PIPELINE_BIND_POINT_GRAPHICS,
                pipeline.pipelineLayout(),
                0,
                bindings,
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
}

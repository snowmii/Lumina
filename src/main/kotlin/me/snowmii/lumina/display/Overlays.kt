package me.snowmii.lumina.display

import com.mojang.blaze3d.ProjectionType
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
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
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.BufferSlice
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.imageBindingOf
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.uniformBuffer
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.SubmitNodeStorage
import net.minecraft.client.renderer.entity.EntityRenderDispatcher
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.LevelRenderState
import net.minecraft.gizmos.SimpleGizmoCollector
import net.minecraft.resources.Identifier
import net.minecraft.util.Util
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRDynamicRendering
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkRect2D
import org.lwjgl.vulkan.VkRenderingAttachmentInfo
import org.lwjgl.vulkan.VkRenderingInfo
import org.lwjgl.vulkan.VkViewport
import org.lwjgl.vulkan.VkWriteDescriptorSet
import java.util.*
import java.util.function.BiConsumer

object OverlayDepth {
    private const val SETTINGS_BYTES = 4 * Float.SIZE_BYTES
    private const val DEPTH_STAGES =
        VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
    private const val DEPTH_WRITE = VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT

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
        if (depth.format != VK10.VK_FORMAT_D32_SFLOAT || target.isClosed) return false
        val backend =
            (RenderSystem.getCompiledPipeline(pipeline) as? FrontendRenderPipeline)?.backendRenderPipeline() as? VulkanRenderPipeline
                ?: return false
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST) as? VulkanGpuSampler ?: return false
        val texBinding = backend.uniforms().indexOfFirst { it.name() == "DepthTexture" }
        val cfgBinding = backend.uniforms().indexOfFirst { it.name() == "LuminaOverlayDepthSettings" }
        if (texBinding < 0 || cfgBinding < 0) return false
        val width = target.getWidth(0)
        val height = target.getHeight(0)
        val cmd = context.allocateRecordingCommandBuffer()
        cmd.drawFullscreenDepth(depth.view, traced.view, width, height, backend, sampler, texBinding, cfgBinding) { stack ->
            val data = Std140Builder.onStack(stack, SETTINGS_BYTES).putVec4(jitterUvX, jitterUvY, 0f, 0f).get()
            context.uploadTransient(data, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM)
        }
        context.enqueueOnEngineEncoder(cmd)
        return true
    }

    private inline fun VkCommandBuffer.drawFullscreenDepth(
        depthView: Long, sourceView: Long, width: Int, height: Int, pipeline: VulkanRenderPipeline,
        sampler: VulkanGpuSampler, texBinding: Int, cfgBinding: Int, upload: (MemoryStack) -> BufferSlice,
    ) = MemoryStack.stackPush().use { stack ->
        val settings = upload(stack)
        memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            DEPTH_STAGES,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT or DEPTH_WRITE,
        )
        val depthAtt =
            VkRenderingAttachmentInfo.calloc(stack).sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO_KHR)
                .imageView(depthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
        val rendering =
            VkRenderingInfo.calloc(stack).sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_INFO_KHR).layerCount(1)
                .pDepthAttachment(depthAtt)
        rendering.renderArea().offset().set(0, 0); rendering.renderArea().extent().set(width, height)
        KHRDynamicRendering.vkCmdBeginRenderingKHR(this, rendering)
        VK10.vkCmdBindPipeline(this, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.withDepthPipeline())
        VK10.vkCmdSetViewport(this, 0, VkViewport.calloc(1, stack).width(width.toFloat()).height(height.toFloat()).maxDepth(1f))
        val scissor = VkRect2D.calloc(1, stack)
        scissor[0].extent().set(width, height)
        VK10.vkCmdSetScissor(this, 0, scissor)
        val writes = VkWriteDescriptorSet.calloc(2, stack)
        writes[0].combinedImage(stack, texBinding, sourceView, sampler.vkSampler())
        writes[1].uniformBuffer(stack, cfgBinding, settings.buffer, settings.offset, settings.size)
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(
            this,
            VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
            pipeline.pipelineLayout(),
            0,
            writes,
        )
        VK10.vkCmdDraw(this, 3, 1, 0, 0)
        KHRDynamicRendering.vkCmdEndRenderingKHR(this)
        memoryBarrier(DEPTH_STAGES, DEPTH_STAGES, DEPTH_WRITE, VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT or DEPTH_WRITE)
    }
}

class WorldOverlays private constructor(
    private val frame: FeatureRenderDispatcher.PreparedFrame,
    private val projection: GpuBufferSlice?,
    private val hasOnTopGizmos: Boolean,
) : AutoCloseable by frame {
    fun draw(
        target: RenderTarget, camera: CameraRenderState, fog: GpuBufferSlice,
        executeSeeThrough: BiConsumer<FeatureRenderDispatcher.PreparedFrame, RenderTarget>,
    ) {
        val colorView = target.colorTextureView ?: return
        val depthView = target.depthTextureView ?: return
        if (!Lumina.session.copyOverlayDepth(target)) return
        val view = RenderSystem.getModelViewStack()
        val prevFog = RenderSystem.getShaderFog()
        val prevProj = RenderSystem.getProjectionMatrixBuffer()
        val prevType = RenderSystem.getProjectionType()
        view.pushMatrix().mul(camera.viewRotationMatrix)
        RenderSystem.setShaderFog(fog)
        if (projection != null) RenderSystem.setProjectionMatrix(projection, ProjectionType.PERSPECTIVE)
        try {
            val encoder = RenderSystem.getDevice().createCommandEncoder()
            encoder.createRenderPass(
                RenderPassDescriptor.builder { "Lumina world overlays" }.withColorAttachment(colorView)
                    .withDepthAttachment(depthView).build(),
            ).use { pass ->
                RenderSystem.bindDefaultUniforms(pass)
                frame.executeSolid(pass); frame.executeTranslucent(pass); frame.executeTranslucentAfterTerrain(pass)
            }
            if (frame.hasAnySeeThrough() && !Lumina.session.renderNativeSeeThrough(target, frame)) {
                executeSeeThrough.accept(frame, target)
            }
            if (hasOnTopGizmos) {
                encoder.createRenderPass(
                    { "Lumina always-on-top overlays" },
                    colorView,
                    Optional.empty(),
                    depthView,
                    OptionalDouble.of(0.0),
                ).use { pass ->
                    RenderSystem.bindDefaultUniforms(pass)
                    frame.executeAlwaysOnTop(pass)
                }
            }
        } finally {
            if (projection != null && prevProj != null) RenderSystem.setProjectionMatrix(prevProj, prevType)
            if (prevFog != null) RenderSystem.setShaderFog(prevFog)
            view.popMatrix()
        }
    }

    companion object {
        @JvmStatic
        fun prepare(
            features: FeatureRenderDispatcher, storage: SubmitNodeStorage, gizmos: SimpleGizmoCollector,
            entities: EntityRenderDispatcher, state: LevelRenderState,
        ): WorldOverlays? {
            val camera = state.cameraRenderState
            storage.setUseImprovedTransparency(false)
            val hasOnTopGizmos = FrameInstrumentation.cpu("world-overlays").use {
                if (LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) {
                    val pose = PoseStack()
                    for (entity in state.entityRenderStates) submitText(entity, entities, pose, storage, camera)
                }
                submitGizmos(gizmos, storage, camera)
            }
            val view = RenderSystem.getModelViewStack()
            view.pushMatrix().mul(camera.viewRotationMatrix)
            val frame = try {
                features.prepareFrame(storage)
            } finally {
                view.popMatrix()
            }
            if (frame.isEmpty) {
                frame.close()
                return null
            }
            Lumina.session.requestOverlayDepth()
            return WorldOverlays(frame, Lumina.session.worldOverlayProjection(), hasOnTopGizmos)
        }

        private fun submitText(
            entity: EntityRenderState, entities: EntityRenderDispatcher, pose: PoseStack,
            storage: SubmitNodeStorage, camera: CameraRenderState,
        ) {
            val isTextDisplay = entity is TextDisplayEntityRenderState
            val hasName = entity.nameTagAttachment != null && (entity.nameTag != null || entity.scoreText != null)
            if (!isTextDisplay && !hasName) return
            val renderer = entities.getRenderer(entity)
            val offset = renderer.getRenderOffset(entity)
            pose.pushPose()
            pose.translate(
                entity.x - camera.pos.x + offset.x, entity.y - camera.pos.y + offset.y, entity.z - camera.pos.z + offset.z,
            )
            if (isTextDisplay) renderer.submit(entity, pose, storage, camera)
            else (renderer as EntityRendererInvoker).`lumina$submitNameDisplay`(entity, pose, storage, camera)
            pose.popPose()
        }

        private fun submitGizmos(gizmos: SimpleGizmoCollector, storage: SubmitNodeStorage, camera: CameraRenderState): Boolean {
            val standard = DrawableGizmoPrimitives()
            val onTop = DrawableGizmoPrimitives()
            val now = Util.getMillis()
            for (g in gizmos.drainGizmos()) g.gizmo().emit(if (g.isAlwaysOnTop) onTop else standard, g.getAlphaMultiplier(now))
            standard.submit(storage, camera, false); onTop.submit(storage, camera, true)
            return !onTop.isEmpty
        }
    }
}

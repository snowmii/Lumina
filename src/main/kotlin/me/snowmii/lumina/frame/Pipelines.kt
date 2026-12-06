package me.snowmii.lumina.frame

import com.mojang.renderpearl.api.pipeline.BindGroupLayout
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.CompareOp
import com.mojang.renderpearl.api.pipeline.DepthStencilState
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.UniformType
import me.snowmii.lumina.Lumina
import net.minecraft.client.renderer.RenderPipelines

object Pipelines {
    private val inputs = BindGroupLayout.builder()
        .withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaExposureSettings", UniformType.UNIFORM_BUFFER)
        .build()
    val PREVIEW: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(Lumina.id("pipeline/pt_preview"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("pt_preview"))
            .withBindGroupLayout(inputs)
            .withColorTargetState(0, ColorTargetState.DEFAULT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build(),
    )
    private val overlayDepthInputs = BindGroupLayout.builder()
        .withUniform("DepthTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaOverlayDepthSettings", UniformType.UNIFORM_BUFFER)
        .build()
    val OVERLAY_DEPTH: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder()
            .withLocation(Lumina.id("pipeline/overlay_depth"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("overlay_depth"))
            .withBindGroupLayout(overlayDepthInputs)
            .withDepthStencilState(DepthStencilState(CompareOp.ALWAYS_PASS, true))
            .withCull(false)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build(),
    )
}

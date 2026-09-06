package me.snowmii.lumina

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.BindGroupLayout
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.UniformType
import net.minecraft.client.renderer.RenderPipelines
import java.util.Optional

object Pipelines {
    private val inputs = BindGroupLayout.builder()
        .withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .build()
    private val previewInputs = BindGroupLayout.builder()
        .withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("SceneTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("DiffuseTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("SpecularTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .build()
    private val floatColor = ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL)

    val MATERIAL_SAMPLERS: BindGroupLayout = BindGroupLayout.builder()
        .withUniform("LuminaNormalAo", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaSpecularRoughness", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaMaterialProperties", UniformType.COMBINED_IMAGE_SAMPLER)
        .build()
    val SURFACE: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(Lumina.id("pipeline/pt_surface"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("pt_surface"))
            .withBindGroupLayout(inputs)
            .withColorTargetState(0, floatColor)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build()
    )
    val PREVIEW: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(Lumina.id("pipeline/pt_preview"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("pt_preview"))
            .withBindGroupLayout(previewInputs)
            .withColorTargetState(0, ColorTargetState.DEFAULT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build()
    )
}

/** Backward-compatibility alias. */
typealias LuminaPipeline = Pipelines

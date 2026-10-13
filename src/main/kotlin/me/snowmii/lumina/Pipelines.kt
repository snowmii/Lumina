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
        .withUniform("LuminaExposureSettings", UniformType.UNIFORM_BUFFER)
        .build()
    private val floatColor = ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL)
    private val sceneInputs = BindGroupLayout.builder()
        .withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("SkyTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("DepthTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaExposureSettings", UniformType.UNIFORM_BUFFER)
        .build()

    val MATERIAL_SAMPLERS: BindGroupLayout = BindGroupLayout.builder()
        .withUniform("LuminaMaterials", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaMaterialSettings", UniformType.UNIFORM_BUFFER)
        .build()
    val SURFACE: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(Lumina.id("pipeline/pt_surface"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("pt_surface"))
            .withBindGroupLayout(sceneInputs)
            .withColorTargetState(0, floatColor)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build()
    )
    val PREVIEW: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(Lumina.id("pipeline/pt_preview"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("pt_preview"))
            .withBindGroupLayout(inputs)
            .withColorTargetState(0, ColorTargetState.DEFAULT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build()
    )
    @JvmField
    val ATMOSPHERE_SKY: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
            .withLocation(Lumina.id("pipeline/sky_atmosphere"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("sky_atmosphere"))
            .withColorTargetState(0, floatColor)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build()
    )
}

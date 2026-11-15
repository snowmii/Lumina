package me.snowmii.lumina.frame

import com.mojang.renderpearl.api.pipeline.BindGroupLayout
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.UniformType
import net.minecraft.client.renderer.RenderPipelines
import me.snowmii.lumina.Lumina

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
            .build()
    )
}

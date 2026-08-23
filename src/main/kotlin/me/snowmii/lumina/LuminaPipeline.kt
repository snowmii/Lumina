package me.snowmii.lumina

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.BindGroupLayout
import com.mojang.renderpearl.api.pipeline.BlendFunction
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.UniformType
import net.minecraft.client.renderer.BindGroupLayouts
import net.minecraft.client.renderer.RenderPipelines
import java.util.Optional

object LuminaPipeline {
	private val INPUTS = BindGroupLayout.builder()
		.withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.build()

	private val FLOAT_COLOR = ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL)

	private val GUIDE_SAMPLERS = BindGroupLayout.builder()
		.withUniform("AlbedoTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("NormalTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("DepthTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("PtSettings", UniformType.UNIFORM_BUFFER)
		.withUniform("SceneVoxels", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("SceneSections", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("SceneTriangles", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("SceneTriangleRanges", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("BlockAtlas", UniformType.COMBINED_IMAGE_SAMPLER)
		.build()

	val SURFACE: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/pt_surface"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("pt_surface"))
			.withBindGroupLayout(INPUTS)
			.withColorTargetState(0, FLOAT_COLOR)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	/** Blit float noisy color into the LDR main/scene target for preview. */
	val PREVIEW: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/pt_preview"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("pt_preview"))
			.withBindGroupLayout(INPUTS)
			.withColorTargetState(0, ColorTargetState.DEFAULT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	val DEBUG_NORMAL: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/debug_normal"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("debug_normal"))
			.withBindGroupLayout(
				BindGroupLayout.builder()
					.withUniform("AlbedoTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("NormalTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.build()
			)
			.withColorTargetState(ColorTargetState.DEFAULT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	val DEBUG_4IN1: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/debug_3in1"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("debug_3in1"))
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(
				BindGroupLayout.builder()
					.withUniform("AlbedoTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("DepthTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("NormalTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.build()
			)
			.withColorTargetState(ColorTargetState.DEFAULT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	val SUN_RAY: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/sun_ray"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("sun_ray"))
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(GUIDE_SAMPLERS)
			.withColorTargetState(0, FLOAT_COLOR)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	val EMISSIVE_RAY: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/emissive_ray"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("emissive_ray"))
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(
				BindGroupLayout.builder()
					.withUniform("AlbedoTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("NormalTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("DepthTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("PtSettings", UniformType.UNIFORM_BUFFER)
					.withUniform("SceneVoxels", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("SceneSections", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("SceneTriangles", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("SceneTriangleRanges", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("EmissiveLights", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("EmissiveRanges", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("BlockAtlas", UniformType.COMBINED_IMAGE_SAMPLER)
					.build()
			)
			.withColorTargetState(
				0,
				ColorTargetState(Optional.of(BlendFunction.ADDITIVE), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
			)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	/** Accumulate multi-spp emissive into history (replace, not additive). */
	val EMISSIVE_ACCUMULATE: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/emissive_accumulate"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("emissive_accumulate"))
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(
				BindGroupLayout.builder()
					.withUniform("AlbedoTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("NormalTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("DepthTexture", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("PtSettings", UniformType.UNIFORM_BUFFER)
					.withUniform("SceneVoxels", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("SceneSections", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("SceneTriangles", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("SceneTriangleRanges", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("EmissiveLights", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("EmissiveRanges", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("BlockAtlas", UniformType.COMBINED_IMAGE_SAMPLER)
					.withUniform("EmissiveHistory", UniformType.COMBINED_IMAGE_SAMPLER)
					.build()
			)
			.withColorTargetState(0, FLOAT_COLOR)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	/** Additive blit of accumulated emissive onto noisyColor. */
	val EMISSIVE_COMBINE: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/emissive_combine"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("emissive_combine"))
			.withBindGroupLayout(
				BindGroupLayout.builder()
					.withUniform("EmissiveHistory", UniformType.COMBINED_IMAGE_SAMPLER)
					.build()
			)
			.withColorTargetState(
				0,
				ColorTargetState(Optional.of(BlendFunction.ADDITIVE), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
			)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)
}

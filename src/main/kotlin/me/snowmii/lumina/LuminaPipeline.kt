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

	private val PREVIEW_INPUTS = BindGroupLayout.builder()
		.withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("SceneTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("DiffuseTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("SpecularTexture", UniformType.COMBINED_IMAGE_SAMPLER)
		.build()

	private val FLOAT_COLOR = ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL)

	val MATERIAL_SAMPLERS: BindGroupLayout = BindGroupLayout.builder()
		.withUniform("LuminaNormalAo", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("LuminaSpecularRoughness", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("LuminaMaterialProperties", UniformType.COMBINED_IMAGE_SAMPLER)
		.build()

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

	val RR_INPUT: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/rr_input"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("rr_input"))
			.withBindGroupLayout(PREVIEW_INPUTS)
			.withColorTargetState(0, FLOAT_COLOR)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	val NORMAL_DEBUG: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/normal_debug"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("normal_debug"))
			.withBindGroupLayout(INPUTS)
			.withColorTargetState(0, ColorTargetState.DEFAULT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	)

	/** Blit float noisy color into the LDR main/scene target for preview. */
	val PREVIEW: RenderPipeline = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
			.withLocation(Lumina.id("pipeline/pt_preview"))
			.withVertexShader("core/screenquad")
			.withFragmentShader(Lumina.id("pt_preview"))
			.withBindGroupLayout(PREVIEW_INPUTS)
			.withColorTargetState(0, ColorTargetState.DEFAULT)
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

package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.gi.PathTraceDescriptorSet
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.RayGenPipeline
import me.snowmii.lumina.vk.pipeline.ShaderPipeline
import org.lwjgl.vulkan.VkCommandBuffer

internal class PathWave(
    context: VulkanContext,
    private val descriptors: PathTraceDescriptorSet,
    private val barrier: (VkCommandBuffer) -> Unit,
    private val indirectBarrier: (VkCommandBuffer) -> Unit,
) : AutoCloseable {
    private class Step(val pipeline: ComputePipeline, val zone: String, val specializationMask: Int)

    private val camera = Step(
        descriptors.createCompute("assets/lumina/shaders/path_camera.spv"),
        "g-wave-camera",
        RR_GUIDES_MODE or REFLECTION_ALWAYS_MODE or NO_BOUNCES_MODE or MULTI_SAMPLE_MODE or RELIEF_MODE or DEPTH_ONLY_MODE,
    )
    private val primary = Step(
        descriptors.createCompute("assets/lumina/shaders/path_primary.spv"),
        "g-wave-primary",
        NEE_AT_MODE or RR_GUIDES_MODE or NO_BOUNCES_MODE or MULTI_SAMPLE_MODE or DEBUG_MODE,
    )
    private val shadow = Step(
        descriptors.createCompute("assets/lumina/shaders/path_shadow.spv"),
        "g-wave-shadow-primary",
        0,
    )
    private val resolve = Step(
        descriptors.createCompute("assets/lumina/shaders/path_resolve.spv"),
        "g-wave-resolve",
        MULTI_SAMPLE_MODE,
    )
    private val steps = listOf(camera, primary, shadow, resolve)
    val serActive: Boolean =
        context.invocationReorderEnabled &&
            System.getProperty("lumina.ser", "true") != "false" &&
            System.getenv("LUMINA_SER") != "0"
    private val rtPipeline: RayGenPipeline = try {
        descriptors.createRayGen(selectBounceShader(serActive), RT_SPEC_MASK)
    } catch (failure: Throwable) {
        steps.asReversed().forEach { it.pipeline.close() }
        throw failure
    }

    val maxDispatchPixels: Long get() = rtPipeline.maxDispatchWidth

    fun ensureCompiled(spec: Int) {
        if (rtPipeline.isCompiled(spec) &&
            camera.pipeline.isCompiled(spec and camera.specializationMask) &&
            primary.pipeline.isCompiled(spec and primary.specializationMask) &&
            shadow.pipeline.isCompiled(0) &&
            resolve.pipeline.isCompiled(spec and resolve.specializationMask)
        ) return
        precompile(listOf(spec))
    }

    fun precompile(specs: List<Int>) {
        val builds = ArrayList<() -> Unit>()
        steps.forEach { step ->
            specs.map { it and step.specializationMask }.distinct()
                .filterNot(step.pipeline::isCompiled)
                .mapTo(builds) { spec -> { step.pipeline.compile(spec) } }
        }
        specs.filterNot(rtPipeline::isCompiled)
            .mapTo(builds) { spec -> { rtPipeline.compile(spec) } }
        if (builds.isNotEmpty()) builds.parallelStream().forEach { it() }
    }

    val shaders: List<ShaderPipeline<*>> get() = steps.map { it.pipeline } + rtPipeline

    fun traceCamera(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(commandBuffer, camera, wave, sample, indirectBarrier)

    fun traceDepthOnly(commandBuffer: VkCommandBuffer, wave: PathWaveFrame) =
        FrameInstrumentation.gpu(commandBuffer, "g-primary-depth").use {
            descriptors.dispatch(commandBuffer, camera.pipeline, wave.width, wave.height, spec = DEPTH_ONLY_MODE)
            barrier(commandBuffer)
        }

    fun tracePrimary(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int, hasBounces: Boolean) =
        dispatchWithBarrier(commandBuffer, primary, wave, sample, if (hasBounces) indirectBarrier else barrier)

    fun traceDebug(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(
            commandBuffer,
            primary,
            wave.copy(spec = (wave.spec and (RR_GUIDES_MODE or MULTI_SAMPLE_MODE)) or DEBUG_MODE),
            sample,
            barrier,
        )

    fun tracePrimaryShadow(
        commandBuffer: VkCommandBuffer,
        wave: PathWaveFrame,
        argsBuffer: Long,
        argsOffset: Long,
    ) {
        if (wave.spec and NEE_AT_MODE == 0) return
        FrameInstrumentation.gpu(commandBuffer, "g-wave-shadow-primary").use {
            descriptors.dispatchIndirect(commandBuffer, shadow.pipeline, argsBuffer, argsOffset, phase = 0, spec = 0)
            indirectBarrier(commandBuffer)
        }
    }

    fun traceBounceHops(
        commandBuffer: VkCommandBuffer,
        wave: PathWaveFrame,
        sample: Int,
        bounceLimit: Int,
        hopArgsAddress: (Int) -> Long,
    ) = FrameInstrumentation.gpu(commandBuffer, "g-wave-bounce").use {
        for (hop in 1..bounceLimit) {
            FrameInstrumentation.gpu(commandBuffer, HOP_ZONES[hop - 1]).use {
                descriptors.traceIndirect(commandBuffer, rtPipeline, wave.spec, hopArgsAddress(hop), sample or (hop shl 16))
                indirectBarrier(commandBuffer)
            }
        }
    }

    fun resolve(commandBuffer: VkCommandBuffer, wave: PathWaveFrame) =
        dispatchWithBarrier(commandBuffer, resolve, wave, sample = 0, barrier)

    private fun dispatchWithBarrier(
        commandBuffer: VkCommandBuffer,
        step: Step,
        wave: PathWaveFrame,
        sample: Int,
        sync: (VkCommandBuffer) -> Unit,
    ) = FrameInstrumentation.gpu(commandBuffer, step.zone).use {
        descriptors.dispatch(commandBuffer, step.pipeline, wave.width, wave.height, phase = sample, spec = wave.spec and step.specializationMask)
        sync(commandBuffer)
    }

    override fun close() {
        rtPipeline.close()
        steps.asReversed().forEach { it.pipeline.close() }
    }

    internal companion object {
        val HOP_ZONES: Array<String> = Array(PathTraceState.MAX_BOUNCE_HOPS) { "g-wave-hop-${it + 1}" }
        private const val RT_SPEC_MASK = NEE_AT_MODE or BOUNCE_NEE_MODE or MULTI_SAMPLE_MODE

        private fun selectBounceShader(serEnabled: Boolean): String = when {
            BounceStepTiming.enabled && serEnabled -> "assets/lumina/shaders/path_bounce_profile_ser_rgen.spv"
            BounceStepTiming.enabled -> "assets/lumina/shaders/path_bounce_profile_rgen.spv"
            serEnabled -> "assets/lumina/shaders/path_bounce_ser_rgen.spv"
            else -> "assets/lumina/shaders/path_bounce_rgen.spv"
        }
    }
}

internal data class PathWaveFrame(val width: Int, val height: Int, val spec: Int)

package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.HardwareComputePipeline
import me.snowmii.lumina.engine.HardwareRayTracingPipeline
import me.snowmii.lumina.engine.SpirvShader
import org.lwjgl.vulkan.VkCommandBuffer

internal class PathWave(
    createPipeline: (String, HardwareComputePipeline?) -> HardwareComputePipeline,
    createRtPipeline: (HardwareComputePipeline) -> HardwareRayTracingPipeline,
    private val barrier: (VkCommandBuffer) -> Unit,
    private val indirectBarrier: (VkCommandBuffer) -> Unit,
) : AutoCloseable {
    private class Step(val pipeline: HardwareComputePipeline, val zone: String, val specializationMask: Int)

    private val camera = Step(
        createPipeline("path_camera", null),
        "g-wave-camera",
        RR_GUIDES_MODE or REFLECTION_ALWAYS_MODE or NO_BOUNCES_MODE or MULTI_SAMPLE_MODE or RELIEF_MODE or DEPTH_ONLY_MODE,
    )
    val bindingOwner: HardwareComputePipeline get() = camera.pipeline
    private val primary = Step(
        createPipeline("path_primary", camera.pipeline),
        "g-wave-primary",
        NEE_AT_MODE or RR_GUIDES_MODE or NO_BOUNCES_MODE or MULTI_SAMPLE_MODE or DEBUG_MODE,
    )
    private val shadow = Step(
        createPipeline("path_shadow", camera.pipeline),
        "g-wave-shadow-primary",
        0,
    )
    private val resolve = Step(
        createPipeline("path_resolve", camera.pipeline),
        "g-wave-resolve",
        MULTI_SAMPLE_MODE,
    )
    private val steps = listOf(camera, primary, shadow, resolve)
    private val rtPipeline: HardwareRayTracingPipeline = try {
        createRtPipeline(camera.pipeline)
    } catch (failure: Throwable) {
        steps.asReversed().forEach { it.pipeline.close() }
        throw failure
    }

    val maxDispatchPixels: Long get() = rtPipeline.maxDispatchWidth
    val serActive: Boolean get() = rtPipeline.serActive

    fun ensureCompiled(spec: Int) {
        if (rtPipeline.isCompiled(spec) &&
            camera.pipeline.isCompiled(spec and camera.specializationMask) &&
            primary.pipeline.isCompiled(spec and primary.specializationMask) &&
            shadow.pipeline.isCompiled(0) &&
            resolve.pipeline.isCompiled(spec and resolve.specializationMask)
        ) return
        precompile(listOf(spec))
    }

    /** Builds every missing pipeline for [specs] across all cores and returns once they exist. Thread-safe. */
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

    val shaders: List<SpirvShader> get() = steps.map { it.pipeline } + rtPipeline

    fun traceCamera(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(commandBuffer, camera, wave, sample, indirectBarrier)

    fun traceDepthOnly(commandBuffer: VkCommandBuffer, wave: PathWaveFrame) =
        LuminaFrameProfiler.gpu(commandBuffer, "g-primary-depth").use {
            camera.pipeline.dispatch(commandBuffer, wave.width, wave.height, spec = DEPTH_ONLY_MODE)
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
        LuminaFrameProfiler.gpu(commandBuffer, "g-wave-shadow-primary").use {
            shadow.pipeline.dispatchIndirect(commandBuffer, argsBuffer, argsOffset, phase = 0, spec = 0)
            indirectBarrier(commandBuffer)
        }
    }

    fun traceBounceHops(
        commandBuffer: VkCommandBuffer,
        wave: PathWaveFrame,
        sample: Int,
        bounceLimit: Int,
        hopArgsAddress: (Int) -> Long,
    ) = LuminaFrameProfiler.gpu(commandBuffer, "g-wave-bounce").use {
        for (hop in 1..bounceLimit) {
            LuminaFrameProfiler.gpu(commandBuffer, HOP_ZONES[hop - 1]).use {
                rtPipeline.traceIndirect(commandBuffer, wave.spec, hopArgsAddress(hop), sample or (hop shl 16))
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
    ) = LuminaFrameProfiler.gpu(commandBuffer, step.zone).use {
        step.pipeline.dispatch(commandBuffer, wave.width, wave.height, phase = sample, spec = wave.spec and step.specializationMask)
        sync(commandBuffer)
    }

    override fun close() {
        rtPipeline.close()
        steps.asReversed().forEach { it.pipeline.close() }
    }

    internal companion object {
        val HOP_ZONES: Array<String> = Array(PathTraceState.MAX_BOUNCE_HOPS) { "g-wave-hop-${it + 1}" }
    }
}

internal data class PathWaveFrame(val width: Int, val height: Int, val spec: Int)

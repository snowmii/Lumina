package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.HardwareComputePipeline
import me.snowmii.lumina.engine.HardwareRayTracingPipeline
import org.lwjgl.vulkan.VkCommandBuffer

internal class PathWave(
    private val createPipeline: (String, HardwareComputePipeline?) -> HardwareComputePipeline,
    createRtPipeline: (HardwareComputePipeline) -> HardwareRayTracingPipeline,
    private val barrier: (VkCommandBuffer) -> Unit,
    private val indirectBarrier: (VkCommandBuffer) -> Unit,
) : AutoCloseable {
    private class Step(val pipeline: HardwareComputePipeline, val zone: String, val specializationMask: Int)

    private val camera = Step(
        createPipeline("path_camera", null),
        "g-wave-camera",
        RR_GUIDES_MODE or REFLECTION_ALWAYS_MODE or NO_BOUNCES_MODE or MULTI_SAMPLE_MODE or RELIEF_MODE,
    )
    val bindingOwner: HardwareComputePipeline get() = camera.pipeline
    private val primary = Step(
        createPipeline("path_primary", camera.pipeline),
        "g-wave-primary",
        NEE_AT_MODE or RR_GUIDES_MODE or NO_BOUNCES_MODE or MULTI_SAMPLE_MODE,
    )
    private val debug = Step(
        createPipeline("path_debug", camera.pipeline),
        "g-wave-primary",
        RR_GUIDES_MODE or MULTI_SAMPLE_MODE,
    )
    private val activeSteps = listOf(camera, primary)
    private val steps = listOf(camera, primary, debug)
    private val rtPipeline: HardwareRayTracingPipeline = try {
        createRtPipeline(camera.pipeline)
    } catch (failure: Throwable) {
        steps.asReversed().forEach { it.pipeline.close() }
        throw failure
    }

    val maxDispatchPixels: Long get() = rtPipeline.maxDispatchWidth

    fun useSettingsOf(settings: HardwareComputePipeline) = steps.forEach {
        if (it.pipeline !== settings) it.pipeline.useSettingsOf(settings)
    }

    /** Builds every missing pipeline for [specs] across all cores and returns once they exist. Thread-safe. */
    fun precompile(specs: List<Int>) {
        val builds = ArrayList<() -> Unit>()
        activeSteps.forEach { step ->
            specs.map { it and step.specializationMask }.distinct()
                .filterNot(step.pipeline::isCompiled)
                .mapTo(builds) { spec -> { step.pipeline.compile(spec) } }
        }
        specs.flatMap { listOf(it, it or REFLECTION_PASS_MODE) }
            .filterNot(rtPipeline::isCompiled)
            .mapTo(builds) { spec -> { rtPipeline.compile(spec) } }
        if (builds.isNotEmpty()) builds.parallelStream().forEach { it() }
    }

    fun reloadShaders(
        swap: (HardwareComputePipeline) -> String?,
        swapRt: (HardwareRayTracingPipeline) -> String? = { null },
    ): List<String> = steps.mapNotNull { swap(it.pipeline) } + listOfNotNull(swapRt(rtPipeline))

    fun traceCamera(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(commandBuffer, camera, wave, sample, indirectBarrier)

    fun tracePrimary(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int, hasBounces: Boolean) =
        dispatchWithBarrier(commandBuffer, primary, wave, sample, if (hasBounces) indirectBarrier else barrier)

    fun traceDebug(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(commandBuffer, debug, wave, sample, barrier)

    fun traceBounces(
        commandBuffer: VkCommandBuffer,
        wave: PathWaveFrame,
        sample: Int,
        traceArgsAddress: Long,
    ) = LuminaFrameProfiler.gpu(commandBuffer, "g-wave-bounce").use {
        rtPipeline.traceIndirect(commandBuffer, wave.spec, traceArgsAddress, sample)
        barrier(commandBuffer)
    }

    fun traceReflections(
        commandBuffer: VkCommandBuffer,
        wave: PathWaveFrame,
        sample: Int,
        traceArgsAddress: Long,
    ) = LuminaFrameProfiler.gpu(commandBuffer, "g-wave-reflection").use {
        rtPipeline.traceIndirect(commandBuffer, wave.spec or REFLECTION_PASS_MODE, traceArgsAddress, sample)
        barrier(commandBuffer)
    }

    private fun dispatchWithBarrier(
        commandBuffer: VkCommandBuffer,
        step: Step,
        wave: PathWaveFrame,
        sample: Int,
        sync: (VkCommandBuffer) -> Unit,
    ) = LuminaFrameProfiler.gpu(commandBuffer, step.zone).use {
        step.pipeline.specialization = wave.spec and step.specializationMask
        step.pipeline.dispatch(commandBuffer, wave.width, wave.height, phase = sample)
        sync(commandBuffer)
    }

    override fun close() {
        rtPipeline.close()
        steps.asReversed().forEach { it.pipeline.close() }
    }
}

internal data class PathWaveFrame(val width: Int, val height: Int, val spec: Int)

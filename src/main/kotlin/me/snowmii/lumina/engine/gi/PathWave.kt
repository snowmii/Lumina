package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.HardwareComputePipeline
import me.snowmii.lumina.engine.HardwareRayTracingPipeline
import me.snowmii.lumina.engine.HardwareRayTracingPipeline.RayGen
import org.lwjgl.vulkan.VkCommandBuffer

internal class PathWave(
    private val createPipeline: (String, HardwareComputePipeline?) -> HardwareComputePipeline,
    createRtPipeline: (HardwareComputePipeline) -> HardwareRayTracingPipeline,
    private val barrier: (VkCommandBuffer) -> Unit,
    private val indirectBarrier: (VkCommandBuffer) -> Unit,
) : AutoCloseable {
    private class Step(val pipeline: HardwareComputePipeline, val zone: String, val specializationMask: Int)

    private val steps = mutableListOf<Step>()
    private val camera = step("camera", bindingSource = null)
    val bindingOwner: HardwareComputePipeline get() = camera.pipeline
    private val primary = step("primary")
    private val walk = step("walk")
    private val sharcUpdate = Step(createPipeline("sharc_update", camera.pipeline), "g-sharc-update", -1)
        .also { steps += it }
    private val resolve = step("resolve")
    private val rtPipeline: HardwareRayTracingPipeline = try {
        createRtPipeline(camera.pipeline)
    } catch (failure: Throwable) {
        steps.asReversed().forEach { it.pipeline.close() }
        throw failure
    }

    val maxDispatchPixels: Long get() = rtPipeline.maxDispatchWidth

    private fun step(
        name: String,
        bindingSource: HardwareComputePipeline? = camera.pipeline,
    ) = Step(
        createPipeline("path_$name", bindingSource),
        "g-wave-$name",
        SHARC_MODE.inv(),
    ).also { steps += it }

    fun useSettingsOf(settings: HardwareComputePipeline) = steps.forEach {
        if (it.pipeline !== settings) it.pipeline.useSettingsOf(settings)
    }

    /** Builds every missing pipeline for [specs] across all cores and returns once they exist. Thread-safe. */
    fun precompile(
        specs: List<Int>,
        cameraExtraSpecs: List<Int> = emptyList(),
        preferSer: Boolean = true,
    ) {
        val builds = ArrayList<() -> Unit>()
        steps.forEach { step ->
            val stepSpecs = if (step === camera) specs + cameraExtraSpecs else specs
            stepSpecs.map { it and step.specializationMask }.distinct()
                .filterNot(step.pipeline::isCompiled)
                .mapTo(builds) { spec -> { step.pipeline.compile(spec) } }
        }
        for (stage in rtStages(preferSer)) {
            specs.map { it and stage.specializationMask }.distinct()
                .filterNot { rtPipeline.isCompiled(stage, it) }
                .mapTo(builds) { spec -> { rtPipeline.compile(stage, spec) } }
        }
        if (builds.isNotEmpty()) builds.parallelStream().forEach { it() }
    }

    private fun rtStages(preferSer: Boolean) = listOf(
        if (preferSer && RayGen.REFLECTION_SER in rtPipeline.rayGenVariants) RayGen.REFLECTION_SER else RayGen.REFLECTION,
        if (preferSer && RayGen.INDIRECT_SER in rtPipeline.rayGenVariants) RayGen.INDIRECT_SER else RayGen.INDIRECT,
        RayGen.REFLECTION_GUIDE,
    )

    fun reloadShaders(
        swap: (HardwareComputePipeline) -> String?,
        swapRt: (HardwareRayTracingPipeline, RayGen) -> String? = { _, _ -> null },
    ): List<String> = steps.mapNotNull { swap(it.pipeline) } +
        rtPipeline.rayGenVariants.mapNotNull { swapRt(rtPipeline, it) }

    fun traceCamera(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(commandBuffer, camera, wave, sample, barrier)

    fun tracePaths(
        commandBuffer: VkCommandBuffer,
        wave: PathWaveFrame,
        sample: Int,
        bounceLimit: Int,
        subsurface: Boolean,
        queues: PathQueues,
        preferSer: Boolean = true,
    ) {
        if (sample == 0 && bounceLimit > 0 && wave.spec and SHARC_MODE != 0) {
            LuminaFrameProfiler.gpu(commandBuffer, sharcUpdate.zone).use {
                sharcUpdate.pipeline.specialization = wave.spec and sharcUpdate.specializationMask
                sharcUpdate.pipeline.dispatch(commandBuffer, (wave.width + 7) / 8, (wave.height + 7) / 8, phase = 0)
            }
            if (subsurface || wave.spec and MULTI_SAMPLE_MODE != 0) barrier(commandBuffer)
        }
        val primaryBarrier = if (bounceLimit > 0) indirectBarrier else barrier
        dispatchWithBarrier(commandBuffer, primary, wave, sample, primaryBarrier)
        if (subsurface && bounceLimit > 0) {
            dispatchIndirect(commandBuffer, walk, wave, sample, queues.buffer, queues.walkArgs, indirectBarrier)
        }
        if (bounceLimit > 0) {
            val (reflVariant, indirectVariant) = rtStages(preferSer)
            LuminaFrameProfiler.gpu(commandBuffer, "g-wave-reflection").use {
                rtPipeline.traceIndirect(commandBuffer, reflVariant, wave.spec, queues.reflTraceArgsAddress, sample)
            }
            LuminaFrameProfiler.gpu(commandBuffer, "g-wave-indirect").use {
                rtPipeline.traceIndirect(commandBuffer, indirectVariant, wave.spec, queues.indirectTraceArgsAddress, sample)
            }
            if (sample == 0 && wave.spec and GUIDE_RAYS_MODE == GUIDE_RAYS_MODE) {
                LuminaFrameProfiler.gpu(commandBuffer, "g-wave-reflection_guide").use {
                    rtPipeline.traceIndirect(
                        commandBuffer,
                        RayGen.REFLECTION_GUIDE,
                        wave.spec,
                        queues.guideTraceArgsAddress,
                        sample,
                    )
                }
            }
            barrier(commandBuffer)
        }
    }

    fun resolve(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(commandBuffer, resolve, wave, sample, barrier)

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

    private fun dispatchIndirect(
        commandBuffer: VkCommandBuffer,
        step: Step,
        wave: PathWaveFrame,
        sample: Int,
        buffer: Long,
        offset: Long,
        sync: (VkCommandBuffer) -> Unit = barrier,
    ) = LuminaFrameProfiler.gpu(commandBuffer, step.zone).use {
        step.pipeline.specialization = wave.spec and step.specializationMask
        step.pipeline.dispatchIndirect(commandBuffer, buffer, offset, phase = sample)
        sync(commandBuffer)
    }

    override fun close() {
        rtPipeline.close()
        steps.asReversed().forEach { it.pipeline.close() }
    }
}

internal data class PathWaveFrame(val width: Int, val height: Int, val spec: Int)

internal data class PathQueues(val buffer: Long, val bufferAddress: Long, val listHeaders: Long) {
    val walkArgs get() = listHeaders
    val reflTraceArgsAddress get() = bufferAddress + listHeaders + LIST_HEADER_BYTES + TRACE_RAYS_INDIRECT_OFFSET
    val indirectTraceArgsAddress get() = bufferAddress + listHeaders + 2L * LIST_HEADER_BYTES + TRACE_RAYS_INDIRECT_OFFSET
    val guideTraceArgsAddress get() = bufferAddress + listHeaders + 3L * LIST_HEADER_BYTES + TRACE_RAYS_INDIRECT_OFFSET

    private companion object {
        const val LIST_HEADER_BYTES = 32L
        const val TRACE_RAYS_INDIRECT_OFFSET = 12L
    }
}

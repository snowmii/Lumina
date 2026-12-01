package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.HardwareRayPipeline
import org.lwjgl.vulkan.VkCommandBuffer

internal class PathWave(
    private val createPipeline: (String, HardwareRayPipeline?) -> HardwareRayPipeline,
    private val barrier: (VkCommandBuffer) -> Unit,
    private val indirectBarrier: (VkCommandBuffer) -> Unit,
) : AutoCloseable {
    private class Step(val pipeline: HardwareRayPipeline, val zone: String, val specializationMask: Int)

    private val steps = mutableListOf<Step>()
    private val camera = step("camera", bindingSource = null)
    val bindingOwner: HardwareRayPipeline get() = camera.pipeline
    private val primary = step("primary")
    private val walk = step("walk")
    private val reflection = step("reflection", usesSharc = true)
    private val indirect = step("indirect", usesSharc = true)
    private val reflectionGuide = step("reflection_guide")
    private val resolve = step("resolve")

    private fun step(
        name: String,
        usesSharc: Boolean = false,
        bindingSource: HardwareRayPipeline? = camera.pipeline,
    ) = Step(createPipeline("path_$name", bindingSource), "g-wave-$name", if (usesSharc) -1 else SHARC_MODE.inv())
        .also { steps += it }

    fun useSettingsOf(settings: HardwareRayPipeline) = steps.forEach {
        if (it.pipeline !== settings) it.pipeline.useSettingsOf(settings)
    }

    fun precompile(specs: List<Int>) = steps.forEach { step ->
        specs.forEach { step.pipeline.specialization = it and step.specializationMask }
    }

    fun reloadShaders(swap: (HardwareRayPipeline) -> String?): List<String> = steps.mapNotNull { swap(it.pipeline) }

    fun traceCamera(commandBuffer: VkCommandBuffer, wave: PathWaveFrame, sample: Int) =
        dispatchWithBarrier(commandBuffer, camera, wave, sample, barrier)

    fun tracePaths(
        commandBuffer: VkCommandBuffer,
        wave: PathWaveFrame,
        sample: Int,
        bounceLimit: Int,
        subsurface: Boolean,
        queues: PathQueues,
    ) {
        val primaryBarrier = if (bounceLimit > 0) indirectBarrier else barrier
        dispatchWithBarrier(commandBuffer, primary, wave, sample, primaryBarrier)
        if (subsurface && bounceLimit > 0) {
            dispatchIndirect(commandBuffer, walk, wave, sample, queues.buffer, queues.walkArgs, indirectBarrier)
        }
        if (bounceLimit > 0) {
            dispatchIndirect(commandBuffer, reflection, wave, sample, queues.buffer, queues.reflArgs)
            dispatchIndirect(commandBuffer, indirect, wave, sample, queues.buffer, queues.indirectArgs)
            if (sample == 0 && wave.spec and GUIDE_RAYS_MODE != 0) {
                dispatchIndirect(commandBuffer, reflectionGuide, wave, sample, queues.buffer, queues.guideArgs)
            }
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

    override fun close() = steps.asReversed().forEach { it.pipeline.close() }
}

internal data class PathWaveFrame(val width: Int, val height: Int, val spec: Int)

internal data class PathQueues(val buffer: Long, val listHeaders: Long) {
    val walkArgs get() = listHeaders
    val reflArgs get() = listHeaders + LIST_HEADER_BYTES
    val indirectArgs get() = listHeaders + 2L * LIST_HEADER_BYTES
    val guideArgs get() = listHeaders + 3L * LIST_HEADER_BYTES

    private companion object {
        const val LIST_HEADER_BYTES = 16L
    }
}

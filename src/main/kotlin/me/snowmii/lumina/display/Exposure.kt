package me.snowmii.lumina.display

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.AsyncGpuReadback
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushLayout
import me.snowmii.lumina.vk.pipeline.storageBuffer
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

class ExposureState {
    var currentExposure = 1.0f; private set
    var sceneLog2Luminance = 0.0f; private set
    var generation = 0L; private set
    var hasMeasurement = false; private set

    fun reset() {
        generation++; hasMeasurement = false; currentExposure = 1.0f; sceneLog2Luminance = 0.0f
    }

    fun acceptMeteredLog2Luminance(log2Luminance: Float, measurementGeneration: Long) {
        if (measurementGeneration != generation || !log2Luminance.isFinite()) return
        sceneLog2Luminance = log2Luminance.coerceIn(MIN_LOG2_LUMINANCE, MAX_LOG2_LUMINANCE)
        hasMeasurement = true
    }

    fun update(dt: Float, autoExposure: Boolean, exposureCompensation: Float): Float {
        currentExposure = if (!autoExposure || !hasMeasurement) computeManualExposure(exposureCompensation)
        else adaptExposure(currentExposure, computeTargetExposure(sceneLog2Luminance, exposureCompensation), dt)
        return currentExposure
    }

    companion object {
        const val MIDDLE_GREY = 0.18f
        const val MIN_LOG2_LUMINANCE = -24f
        const val MAX_LOG2_LUMINANCE = 16f
        const val MIN_COMPENSATION_EV = -4f
        const val MAX_COMPENSATION_EV = 4f
        const val DARK_ADAPTATION_STRENGTH = 0.5f

        private val LOG2_MIDDLE_GREY = log2(MIDDLE_GREY)
        private const val BRIGHT_ADAPTATION_SECONDS = 0.2f
        private const val DARK_ADAPTATION_SECONDS = 1.5f
        private const val ADAPTATION_STRENGTH = 0.85f

        fun computeManualExposure(exposureCompensation: Float) =
            2f.pow(
                if (exposureCompensation.isFinite()) exposureCompensation.coerceIn(
                    MIN_COMPENSATION_EV,
                    MAX_COMPENSATION_EV,
                ) else 0f,
            )

        fun computeTargetExposure(log2Luminance: Float, exposureCompensation: Float = 0f): Float {
            val metered = if (log2Luminance.isFinite()) log2Luminance.coerceIn(
                MIN_LOG2_LUMINANCE,
                MAX_LOG2_LUMINANCE,
            ) else LOG2_MIDDLE_GREY
            val stops = LOG2_MIDDLE_GREY - metered
            return 2f.pow(stops * if (stops > 0f) DARK_ADAPTATION_STRENGTH else ADAPTATION_STRENGTH) * computeManualExposure(
                exposureCompensation,
            )
        }

        fun adaptExposure(currentExposure: Float, targetExposure: Float, dt: Float): Float {
            val cur = if (currentExposure.isFinite() && currentExposure > 0f) currentExposure else 1f
            val tgt = if (targetExposure.isFinite() && targetExposure > 0f) targetExposure else cur
            val tau = if (tgt < cur) BRIGHT_ADAPTATION_SECONDS else DARK_ADAPTATION_SECONDS
            val alpha = 1.0f - exp(-(if (dt.isFinite()) max(dt, 0f) else 0f) / tau)
            return 2f.pow(log2(cur) + (log2(tgt) - log2(cur)) * alpha)
        }
    }
}

class ExposureMeter(context: VulkanContext) : AutoCloseable {
    private class Slot(context: VulkanContext) : AutoCloseable {
        val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
        var generation = 0L
        var sequence = -1L
        override fun close() = readback.close()
    }

    private val layout = PushLayout(
        context, VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1, 2),
        listOf(
            VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
            VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
            VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        ),
    )
    private val pipeline =
        ComputePipeline(context, "assets/lumina/shaders/exposure_meter.spv", layout.handle, VK10.VK_NULL_HANDLE)
            .also { it.compile(PASS_REDUCE) }
    private val histogram = DeviceBuffer.createDeviceLocal(
        context.vkDevice, HISTOGRAM_BYTES,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, deviceAddress = false,
    )
    private val slots = Array(RING_SLOTS) { Slot(context) }
    private var histogramInitialized = false
    private var nextSlot = 0
    private var recordSequence = 0L
    private var recordedSlot: Slot? = null

    fun poll(state: ExposureState) {
        var latest: Slot? = null
        var value = 0f
        for (slot in slots) {
            val buf = slot.readback.pollIfComplete() ?: continue
            if (latest == null || slot.sequence > latest.sequence) {
                latest = slot; value = buf.getFloat(0)
            }
        }
        latest?.let { state.acceptMeteredLog2Luminance(value, it.generation) }
    }

    fun record(command: VkCommandBuffer, radiance: ImageBinding, generation: Long) {
        val slot = acquireSlot() ?: return
        slot.generation = generation; slot.sequence = ++recordSequence; recordedSlot = slot
        val rw = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT
        if (!histogramInitialized) {
            VK10.vkCmdFillBuffer(command, histogram.handle(), 0L, HISTOGRAM_BYTES, 0)
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                rw,
            )
        }
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            rw,
        )
        pipeline.bind(command, PASS_HISTOGRAM)
        layout.pushDescriptors(command, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, 3) { stack, writes ->
            writes.get().storageImage(stack, 0, radiance.view)
            writes.get().storageBuffer(stack, 1, histogram.handle(), 0L, HISTOGRAM_BYTES)
            writes.get().storageBuffer(stack, 2, slot.readback.handle, 0L, RESULT_BYTES)
        }
        VK10.vkCmdDispatch(command, METER_WIDTH, METER_HEIGHT, 1)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            rw,
        )
        pipeline.bind(command, PASS_REDUCE)
        VK10.vkCmdDispatch(command, 1, 1, 1)
        slot.readback.recordHostBarrier(
            command,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            RESULT_BYTES,
        )
    }

    fun submitted(token: CompletionToken) {
        val slot = recordedSlot ?: return
        recordedSlot = null; histogramInitialized = true; slot.readback.onSubmitted(token)
    }

    private fun acquireSlot(): Slot? = (0 until RING_SLOTS).firstNotNullOfOrNull { offset ->
        val i = (nextSlot + offset) % RING_SLOTS
        slots[i].takeIf { it.readback.beginRecord(RESULT_BYTES) }?.also { nextSlot = (i + 1) % RING_SLOTS }
    }

    override fun close() {
        recordedSlot = null; pipeline.close(); layout.close(); histogram.close(); slots.forEach(Slot::close)
    }

    private companion object {
        const val PASS_HISTOGRAM = 0
        const val PASS_REDUCE = 1
        const val METER_WIDTH = 64
        const val METER_HEIGHT = 36
        const val HISTOGRAM_BYTES = 256L * 2L * Int.SIZE_BYTES
        const val RESULT_BYTES = Float.SIZE_BYTES.toLong()
        const val RING_SLOTS = 3
    }
}

package me.snowmii.lumina.display

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.AsyncGpuReadback
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushComputeLayout
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushDescriptors
import me.snowmii.lumina.vk.pipeline.storageBuffer
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

class ExposureMeter(context: VulkanContext) : AutoCloseable {
    private val layout = PushComputeLayout(
        context,
        listOf(RADIANCE_BINDING, HISTOGRAM_BINDING, RESULT_BINDING),
        listOf(
            VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
            VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
            VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        ),
    )
    private val pipeline = ComputePipeline(
        context, "assets/lumina/shaders/exposure_meter.spv", layout.handle, VK10.VK_NULL_HANDLE,
    ).also { it.compile(PASS_REDUCE) }
    private val histogram = DeviceBuffer.createDeviceLocal(
        context.requireVkDevice(),
        HISTOGRAM_BYTES,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        deviceAddress = false,
    )
    private val slots = Array(RING_SLOTS) { ReadbackSlot(context) }
    private var histogramInitialized = false
    private var nextSlot = 0
    private var recordSequence = 0L
    private var recordedSlot: ReadbackSlot? = null

    fun poll(state: ExposureState) {
        var latest: ReadbackSlot? = null
        var latestLog2Luminance = 0f
        for (slot in slots) {
            val readback = slot.readback.pollIfComplete() ?: continue
            if (latest == null || slot.sequence > latest.sequence) {
                latest = slot
                latestLog2Luminance = readback.getFloat(0)
            }
        }
        latest?.let { state.acceptMeteredLog2Luminance(latestLog2Luminance, it.generation) }
    }

    fun record(command: VkCommandBuffer, radiance: ImageBinding, generation: Long) {
        val slot = acquireSlot() ?: return
        slot.generation = generation
        slot.sequence = ++recordSequence
        recordedSlot = slot

        if (!histogramInitialized) {
            VK10.vkCmdFillBuffer(command, histogram.handle(), 0L, HISTOGRAM_BYTES, 0)
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
        }
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        pipeline.bind(command, PASS_HISTOGRAM)
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout.handle, 3, null) { stack, writes ->
            writes.get().storageImage(stack, RADIANCE_BINDING, radiance.view)
            writes.get().storageBuffer(stack, HISTOGRAM_BINDING, histogram.handle(), 0L, HISTOGRAM_BYTES)
            writes.get().storageBuffer(stack, RESULT_BINDING, slot.readback.handle, 0L, RESULT_BYTES)
        }
        command.dispatchGroups(METER_WIDTH, METER_HEIGHT)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        pipeline.bind(command, PASS_REDUCE)
        command.dispatchGroups(1, 1)
        slot.readback.recordHostBarrier(
            command, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT, RESULT_BYTES,
        )
    }

    fun submitted(token: CompletionToken) {
        val slot = recordedSlot ?: return
        recordedSlot = null
        histogramInitialized = true
        slot.readback.onSubmitted(token)
    }

    private fun acquireSlot(): ReadbackSlot? {
        for (offset in 0 until RING_SLOTS) {
            val index = (nextSlot + offset) % RING_SLOTS
            if (slots[index].readback.beginRecord(RESULT_BYTES)) {
                nextSlot = (index + 1) % RING_SLOTS
                return slots[index]
            }
        }
        return null
    }

    override fun close() {
        recordedSlot = null
        pipeline.close()
        layout.close()
        histogram.close()
        slots.forEach(ReadbackSlot::close)
    }

    private class ReadbackSlot(context: VulkanContext) : AutoCloseable {
        val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
        var generation = 0L
        var sequence = -1L

        override fun close() = readback.close()
    }

    private companion object {
        const val RADIANCE_BINDING = 0
        const val HISTOGRAM_BINDING = 1
        const val RESULT_BINDING = 2
        const val PASS_HISTOGRAM = 0
        const val PASS_REDUCE = 1
        const val METER_WIDTH = 64
        const val METER_HEIGHT = 36
        const val HISTOGRAM_BINS = 256
        const val HISTOGRAM_BYTES = HISTOGRAM_BINS.toLong() * 2L * Int.SIZE_BYTES
        const val RESULT_BYTES = Float.SIZE_BYTES.toLong()
        const val RING_SLOTS = 3
    }
}

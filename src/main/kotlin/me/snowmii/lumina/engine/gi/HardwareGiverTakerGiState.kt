package me.snowmii.lumina.engine.gi

import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferMemoryBarrier
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice

/**
 * GPU-only giver accumulation storage.
 */
class HardwareGiverTakerGiState(private val context: VulkanContext) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()
    private val contextPhysicalDevice = context.requireVkPhysicalDevice()

    private var accumulation: DeviceBuffer? = null
    private var accumulationWidth = 0
    private var accumulationHeight = 0

    fun accumulationHandle(width: Int, height: Int): Long {
        if (width != accumulationWidth || height != accumulationHeight) {
            accumulation?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(device) } }
            accumulation = DeviceBuffer.createDeviceLocal(
                device,
                contextPhysicalDevice,
                HardwareGiverTakerGiLayout.accumulationBytes(width, height),
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                false,
            )
            accumulationWidth = width
            accumulationHeight = height
        }
        return requireNotNull(accumulation).handle()
    }

    fun invalidate() {
        // No persistent state across frames
    }

    fun clearAccumulation(commandBuffer: VkCommandBuffer, width: Int, height: Int) {
        val handle = accumulationHandle(width, height)
        val bytes = HardwareGiverTakerGiLayout.accumulationBytes(width, height)
        VK10.vkCmdFillBuffer(commandBuffer, handle, 0L, bytes, 0)
        MemoryStack.stackPush().use { stack ->
            val barrier = VkBufferMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .buffer(handle).offset(0L).size(bytes)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, barrier, null,
            )
        }
    }

    override fun close() {
        accumulation?.destroy(device)
        accumulation = null
    }
}

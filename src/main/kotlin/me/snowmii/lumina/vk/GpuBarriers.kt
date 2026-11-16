package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier

object GpuBarriers {
    private const val BUILD_STAGE = KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
    private const val CONSUMER_STAGES = BUILD_STAGE or VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
    private const val AS_READ = KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR

    @JvmStatic
    fun afterTransfer(cmd: VkCommandBuffer) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(AS_READ or VK10.VK_ACCESS_SHADER_READ_BIT or
                    VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, CONSUMER_STAGES, 0, barrier, null, null)
        }
    }

    /** Makes a build's output visible to consumers and orders reuse of its scratch range. */
    @JvmStatic
    fun afterAccelerationStructureBuild(cmd: VkCommandBuffer) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            val buildAccess = AS_READ or KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(buildAccess)
                .dstAccessMask(buildAccess or VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT)
            VK10.vkCmdPipelineBarrier(cmd, BUILD_STAGE, CONSUMER_STAGES, 0, barrier, null, null)
        }
    }
}

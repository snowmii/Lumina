package me.snowmii.lumina.vk.commands

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferMemoryBarrier
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkMemoryBarrier

/** One colour image's layout change and the writes and reads it orders. */
class ImageTransition(val image: Long, val from: Int, val to: Int, val srcAccess: Int, val dstAccess: Int)

private const val BUILD_STAGE = KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
private const val CONSUMER_STAGES = BUILD_STAGE or VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
private const val AS_READ = KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR

fun VkCommandBuffer.memoryBarrier(srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int) {
    MemoryStack.stackPush().use { stack ->
        val barrier = VkMemoryBarrier.calloc(1, stack)
        barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
            .srcAccessMask(srcAccess).dstAccessMask(dstAccess)
        VK10.vkCmdPipelineBarrier(this, srcStage, dstStage, 0, barrier, null, null)
    }
}

/** Records [record]'s transfer between shader work on [shaderStages], indirect argument reads included. */
inline fun VkCommandBuffer.transferBetweenShaders(shaderStages: Int, record: () -> Unit) {
    val stages = shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT
    val shaderAccess = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT
    memoryBarrier(
        stages, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        shaderAccess, VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
    )
    record()
    memoryBarrier(
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, stages,
        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, shaderAccess or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
    )
}

fun VkCommandBuffer.bufferBarrier(
    buffer: Long, size: Long, srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int,
) {
    MemoryStack.stackPush().use { stack ->
        val barrier = VkBufferMemoryBarrier.calloc(1, stack)
        barrier[0].sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
            .srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            .buffer(buffer).offset(0L).size(size)
        VK10.vkCmdPipelineBarrier(this, srcStage, dstStage, 0, null, barrier, null)
    }
}

fun VkCommandBuffer.imageBarriers(srcStage: Int, dstStage: Int, transitions: List<ImageTransition>) {
    MemoryStack.stackPush().use { stack ->
        val barriers = VkImageMemoryBarrier.calloc(transitions.size, stack)
        for (index in transitions.indices) {
            val transition = transitions[index]
            val barrier = barriers[index].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .image(transition.image).oldLayout(transition.from).newLayout(transition.to)
                .srcAccessMask(transition.srcAccess).dstAccessMask(transition.dstAccess)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            barrier.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .levelCount(VK10.VK_REMAINING_MIP_LEVELS).layerCount(VK10.VK_REMAINING_ARRAY_LAYERS)
        }
        VK10.vkCmdPipelineBarrier(this, srcStage, dstStage, 0, null, null, barriers)
    }
}

fun VkCommandBuffer.transitionToGeneral(
    dstStage: Int,
    dstAccess: Int,
    vararg images: Long,
    levelCount: Int = VK10.VK_REMAINING_MIP_LEVELS,
    layerCount: Int = VK10.VK_REMAINING_ARRAY_LAYERS,
) {
    MemoryStack.stackPush().use { stack ->
        val barriers = VkImageMemoryBarrier.calloc(images.size, stack)
        for (index in images.indices) {
            val barrier = barriers[index].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .image(images[index])
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .srcAccessMask(0).dstAccessMask(dstAccess)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            barrier.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .levelCount(levelCount).layerCount(layerCount)
        }
        VK10.vkCmdPipelineBarrier(this, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, dstStage, 0, null, null, barriers)
    }
}

fun VkCommandBuffer.barrierAfterTransfer() = memoryBarrier(
    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
    CONSUMER_STAGES,
    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
    AS_READ or VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
)

fun VkCommandBuffer.barrierAfterComputeWrites() = memoryBarrier(
    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
    CONSUMER_STAGES,
    VK10.VK_ACCESS_SHADER_WRITE_BIT,
    VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT,
)

fun VkCommandBuffer.barrierAfterAccelerationStructureBuild() {
    val buildAccess = AS_READ or KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR
    memoryBarrier(
        BUILD_STAGE,
        CONSUMER_STAGES,
        buildAccess,
        buildAccess or VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT,
    )
}

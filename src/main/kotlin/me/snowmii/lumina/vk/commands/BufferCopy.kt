package me.snowmii.lumina.vk.commands

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer

fun VkCommandBuffer.copyBuffer(
    source: Long, destination: Long, size: Long, sourceOffset: Long = 0L, destinationOffset: Long = 0L,
) {
    MemoryStack.stackPush().use { stack ->
        val region = VkBufferCopy.calloc(1, stack)
        region[0].srcOffset(sourceOffset).dstOffset(destinationOffset).size(size)
        VK10.vkCmdCopyBuffer(this, source, destination, region)
    }
}

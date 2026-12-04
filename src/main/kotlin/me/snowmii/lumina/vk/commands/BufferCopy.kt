package me.snowmii.lumina.vk.commands

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.IntBuffer

fun VkCommandBuffer.copyBuffer(
    source: Long, destination: Long, size: Long, sourceOffset: Long = 0L, destinationOffset: Long = 0L,
) {
    MemoryStack.stackPush().use { stack ->
        val region = VkBufferCopy.calloc(1, stack)
        region[0].srcOffset(sourceOffset).dstOffset(destinationOffset).size(size)
        VK10.vkCmdCopyBuffer(this, source, destination, region)
    }
}

internal fun VkCommandBuffer.copyBuffer(source: Long, destination: Long, regions: VkBufferCopy.Buffer) {
    VK10.vkCmdCopyBuffer(this, source, destination, regions)
}

internal fun VkCommandBuffer.fillBuffer(buffer: Long, offset: Long, size: Long, value: Int) {
    VK10.vkCmdFillBuffer(this, buffer, offset, size, value)
}

internal fun VkCommandBuffer.updateBuffer(buffer: Long, offset: Long, size: Long, address: Long) {
    VK10.nvkCmdUpdateBuffer(this, buffer, offset, size, address)
}

internal fun VkCommandBuffer.updateBuffer(buffer: Long, offset: Long, data: IntBuffer) {
    VK10.vkCmdUpdateBuffer(this, buffer, offset, data)
}

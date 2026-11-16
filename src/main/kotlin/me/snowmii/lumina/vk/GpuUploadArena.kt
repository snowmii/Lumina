package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.function.Consumer

class GpuUploadArena(private val context: VulkanContext, capacity: Long) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val staging = DeviceBuffer.createStaging(device, context.requireVkPhysicalDevice(), capacity)
    private val ring = TokenRingAllocator(staging.size())
    private var hostScratch: ByteBuffer? = null

    fun upload(commandBuffer: VkCommandBuffer, destination: BufferRange, alignment: Long, fill: Consumer<ByteBuffer>) {
        require(destination.size <= Int.MAX_VALUE) { "Upload exceeds ByteBuffer capacity" }
        val bytes = destination.size.toInt()
        ring.reclaim(context.completedToken())
        val source = ring.allocate(destination.size, alignment)
        try {
            if (staging.isMapped()) {
                val target = MemoryUtil.memByteBuffer(staging.mappedAddress() + source.offset, bytes)
                    .order(ByteOrder.LITTLE_ENDIAN)
                fill.accept(target)
            } else {
                val host = hostScratch(bytes)
                host.clear().limit(bytes).order(ByteOrder.LITTLE_ENDIAN)
                fill.accept(host)
                host.rewind().limit(bytes)
                staging.write(device, source.offset, host)
            }
            MemoryStack.stackPush().use { stack ->
                val copy = VkBufferCopy.calloc(1, stack)
                copy[0].srcOffset(source.offset).dstOffset(destination.offset).size(destination.size)
                VK10.vkCmdCopyBuffer(commandBuffer, staging.handle(), destination.buffer.handle(), copy)
            }
        } catch (failure: Throwable) {
            if (failure is RuntimeException || failure is Error) ring.abortPending()
            throw failure
        }
    }

    fun seal(token: GpuCompletionToken) = ring.seal(token)

    fun abortPending() = ring.abortPending()

    override fun close() {
        ring.reclaim(context.completedToken())
        check(ring.isEmpty()) { "Upload arena still has in-flight ranges" }
        staging.destroy(device)
        hostScratch?.let(MemoryUtil::memFree)
        hostScratch = null
    }

    private fun hostScratch(bytes: Int): ByteBuffer {
        val existing = hostScratch
        if (existing != null && existing.capacity() >= bytes) return existing
        if (existing != null) MemoryUtil.memFree(existing)
        return MemoryUtil.memAlloc(bytes).order(ByteOrder.LITTLE_ENDIAN).also { hostScratch = it }
    }
}

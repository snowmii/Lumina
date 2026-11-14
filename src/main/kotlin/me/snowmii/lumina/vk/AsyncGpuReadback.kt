package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class AsyncGpuReadback(private val context: VulkanContext, private val usage: Int) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var mapped: ByteBuffer? = null
    private var pending: GpuCompletionToken? = null
    private var recording = false

    val busy: Boolean get() = pending != null
    val handle: Long get() = requireNotNull(buffer) { "readback buffer was not prepared" }.handle()

    fun pollIfComplete(): ByteBuffer? {
        val token = pending ?: return null
        if (!context.isComplete(token)) return null
        pending = null
        return mapped?.clear()
    }

    fun discardCompleted() {
        pending?.let { if (context.isComplete(it)) pending = null }
    }

    fun beginRecord(size: Long): Boolean {
        recording = false
        if (pending != null) return false
        if (buffer?.size() != size) replace(size)
        return true
    }

    fun recordHostBarrier(command: VkCommandBuffer, srcStage: Int, srcAccess: Int) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(srcAccess).dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT)
            VK10.vkCmdPipelineBarrier(command, srcStage, VK10.VK_PIPELINE_STAGE_HOST_BIT, 0, barrier, null, null)
        }
        recording = true
    }

    fun onSubmitted(token: GpuCompletionToken) {
        if (recording) {
            pending = token
            recording = false
        }
    }

    private fun replace(size: Long) {
        require(size in 1..Int.MAX_VALUE) { "readback size $size exceeds a mapped ByteBuffer" }
        val device = context.requireVkDevice()
        val replacement = DeviceBuffer.createHostTransfer(device, context.requireVkPhysicalDevice(), size, usage, true)
        val replacementBytes = prepareReadback(replacement, {
            MemoryUtil.memByteBuffer(it.mapPersistently(device), size.toInt()).order(ByteOrder.nativeOrder())
        }, { it.destroy(device) })
        val previous = buffer
        buffer = replacement
        mapped = replacementBytes
        previous?.destroy(device)
    }

    override fun close() {
        val previous = buffer
        buffer = null
        mapped = null
        pending = null
        recording = false
        previous?.destroy(context.requireVkDevice())
    }
}

internal inline fun <T, R> prepareReadback(allocation: T, initialize: (T) -> R, release: (T) -> Unit): R {
    val initialized = runCatching { initialize(allocation) }
    initialized.exceptionOrNull()?.let { failure ->
        runCatching { release(allocation) }.exceptionOrNull()?.let(failure::addSuppressed)
    }
    return initialized.getOrThrow()
}

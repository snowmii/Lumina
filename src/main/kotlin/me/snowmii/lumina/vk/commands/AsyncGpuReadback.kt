package me.snowmii.lumina.vk.commands

import me.snowmii.lumina.vk.device.GpuCompletionToken
import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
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
        GpuBarriers.memory(command, srcStage, VK10.VK_PIPELINE_STAGE_HOST_BIT, srcAccess, VK10.VK_ACCESS_HOST_READ_BIT)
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
        val replacement = DeviceBuffer.createHostVisible(context.requireVkDevice(), size, usage, preferCached = true)
        val replacementBytes = MemoryUtil.memByteBuffer(replacement.mappedAddress(), size.toInt()).order(ByteOrder.nativeOrder())
        val previous = buffer
        buffer = replacement
        mapped = replacementBytes
        previous?.close()
    }

    override fun close() {
        val previous = buffer
        buffer = null
        mapped = null
        pending = null
        recording = false
        previous?.close()
    }
}

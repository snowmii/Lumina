package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.AsyncGpuReadback
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkBufferMemoryBarrier
import org.lwjgl.vulkan.VkCommandBuffer

internal class ProxyRequestReadback(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val slots = ArrayList<Slot>()
    private var closed = false
    private var generation = 0L
    private var merged = IntArray(0)

    @Synchronized
    fun acquire(slotCount: Int): Lease? {
        check(!closed)
        val size = Integer.highestOneBit(maxOf(1, (slotCount + 31) / 32 * 2 - 1)).toLong() * Int.SIZE_BYTES
        var slot = slots.firstOrNull { !it.leased && it.token == null && it.size >= size }
        if (slot == null) {
            val unused = slots.firstOrNull { !it.leased && it.token == null }
            if (unused != null) {
                slots.remove(unused)
                unused.destroy()
            } else if (slots.size >= RING_SIZE) {
                return null
            }
            slot = Slot(size).also(slots::add)
        }
        slot.leased = true
        slot.slotCount = slotCount
        slot.generation = generation
        return Lease(slot)
    }

    @Synchronized
    fun invalidate() {
        generation++
    }

    @Synchronized
    fun poll(): IntArray {
        var wordCount = 0
        for (slot in slots) {
            val token = slot.token ?: continue
            if (!context.isComplete(token)) continue
            val bytes = slot.readback.pollIfComplete()
            if (bytes != null && slot.generation == generation) {
                val words = (slot.slotCount + 31) / 32
                if (merged.size < words) merged = merged.copyOf(words)
                for (wordIndex in 0 until words) merged[wordIndex] = merged[wordIndex] or bytes.getInt(wordIndex * Int.SIZE_BYTES)
                wordCount = maxOf(wordCount, words)
            }
            slot.token = null
        }
        var count = 0
        for (wordIndex in 0 until wordCount) count += Integer.bitCount(merged[wordIndex])
        val result = IntArray(count)
        var next = 0
        for (wordIndex in 0 until wordCount) {
            var bits = merged[wordIndex]
            merged[wordIndex] = 0
            while (bits != 0) {
                result[next++] = wordIndex * 32 + Integer.numberOfTrailingZeros(bits)
                bits = bits and (bits - 1)
            }
        }
        return result
    }

    internal inner class Lease internal constructor(private val slot: Slot) : AutoCloseable {
        private var live = true
        private var copied = false
        private var token: GpuCompletionToken? = null
        val bufferHandle: Long get() = slot.deviceBuffer.handle()
        val sizeBytes: Long get() = slot.size

        fun clear(command: VkCommandBuffer) {
            check(live)
            VK10.vkCmdFillBuffer(command, bufferHandle, 0L, sizeBytes, 0)
            bufferBarrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
        }

        fun recordReadback(command: VkCommandBuffer) {
            check(live && !copied)
            check(slot.readback.beginRecord(sizeBytes))
            bufferBarrier(command, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT)
            MemoryStack.stackPush().use { stack ->
                val copy = VkBufferCopy.calloc(1, stack)
                copy[0].srcOffset(0L).dstOffset(0L).size(sizeBytes)
                VK10.vkCmdCopyBuffer(command, bufferHandle, slot.readback.handle, copy)
            }
            slot.readback.recordHostBarrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            copied = true
        }

        private fun bufferBarrier(command: VkCommandBuffer, srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int) {
            MemoryStack.stackPush().use { stack ->
                val barrier = VkBufferMemoryBarrier.calloc(1, stack)
                barrier[0].sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                    .srcAccessMask(srcAccess).dstAccessMask(dstAccess)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .buffer(bufferHandle).offset(0L).size(sizeBytes)
                VK10.vkCmdPipelineBarrier(command, srcStage, dstStage, 0, null, barrier, null)
            }
        }

        fun markSubmitted(value: GpuCompletionToken) {
            check(live)
            if (token == null || value > token!!) token = value
        }

        override fun close() = synchronized(this@ProxyRequestReadback) {
            if (!live) return@synchronized
            live = false
            slot.leased = false
            val submitted = token
            slot.token = submitted
            if (submitted != null && copied) slot.readback.onSubmitted(submitted)
            if (closed) retire(slot)
        }
    }

    internal inner class Slot(val size: Long) {
        val deviceBuffer = DeviceBuffer.createDeviceLocal(device, context.requireVkPhysicalDevice(), size,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false)
        val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
        var leased = false
        var token: GpuCompletionToken? = null
        var slotCount = 0
        var generation = 0L

        fun destroy() {
            readback.close()
            deviceBuffer.destroy(device)
        }
    }

    private fun retire(slot: Slot) {
        val token = slot.token
        if (token == null) slot.destroy() else context.retire(token) { slot.destroy() }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        for (slot in slots) if (!slot.leased) retire(slot)
        slots.clear()
    }

    private companion object {
        const val RING_SIZE = 8
    }
}

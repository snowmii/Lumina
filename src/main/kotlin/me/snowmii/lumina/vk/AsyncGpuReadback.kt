package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One persistently mapped GPU-to-host buffer with a single readback in flight; never waits for the GPU.
 * Prefers host-cached coherent memory. The buffer is only resized or rewritten after its last
 * submission completed, and is read in place without per-poll mapping or host copies.
 */
internal class AsyncGpuReadback(private val context: VulkanContext, private val usage: Int) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var mapped: ByteBuffer? = null
    private var pending: GpuCompletionToken? = null
    private var recording = false
    private var memoryProperties: Int? = null

    val busy: Boolean get() = pending != null
    val handle: Long get() = requireNotNull(buffer) { "readback buffer was not prepared" }.handle()

    /** Completed bytes in native order, valid until the next [beginRecord]; null while none or in flight. */
    fun pollIfComplete(): ByteBuffer? {
        val token = pending ?: return null
        if (!context.isComplete(token)) return null
        pending = null
        return mapped?.clear()
    }

    /** Drops a completed readback without reading it. */
    fun discardCompleted() {
        pending?.let { if (context.isComplete(it)) pending = null }
    }

    /** Ensures a [size]-byte buffer for a new recording; false while the previous readback is in flight. */
    fun beginRecord(size: Long): Boolean {
        recording = false
        if (pending != null) return false
        if (buffer?.size() != size) replace(size)
        return true
    }

    /** Makes [srcAccess] writes visible to the host; the recording is only armed once this is recorded. */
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
        val properties = memoryProperties ?: MemoryStack.stackPush().use { stack ->
            val memory = VkPhysicalDeviceMemoryProperties.calloc(stack)
            VK10.vkGetPhysicalDeviceMemoryProperties(context.requireVkPhysicalDevice(), memory)
            readbackMemoryProperties(IntArray(memory.memoryTypeCount()) { memory.memoryTypes(it).propertyFlags() })
        }.also { memoryProperties = it }
        fun create(flags: Int) = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), size, usage, flags, false)
        val replacement = try {
            create(properties)
        } catch (failure: IllegalStateException) {
            // A physical memory type may not be compatible with this buffer's memoryTypeBits.
            // Fall back only for that capability failure; allocation/device failures propagate.
            if (properties and VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT == 0 ||
                failure.message != "No suitable Vulkan memory type for properties $properties") throw failure
            val coherent = properties and VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT.inv()
            memoryProperties = coherent
            create(coherent)
        }
        val replacementBytes = prepareReadback(replacement, {
            MemoryUtil.memByteBuffer(it.mapPersistently(device), size.toInt()).order(ByteOrder.nativeOrder())
        }, { it.destroy(device) })
        // Keep the completed old allocation valid until the replacement is mapped.
        val previous = buffer
        buffer = replacement
        mapped = replacementBytes
        previous?.destroy(device)
    }

    /** The owner waits for device idle before closing. */
    override fun close() {
        val previous = buffer
        buffer = null
        mapped = null
        pending = null
        recording = false
        previous?.destroy(context.requireVkDevice())
    }
}

/** A mapping failure releases only the new buffer; its owner has not adopted it yet. */
internal inline fun <T, R> prepareReadback(allocation: T, initialize: (T) -> R, release: (T) -> Unit): R {
    val initialized = runCatching { initialize(allocation) }
    initialized.exceptionOrNull()?.let { failure ->
        runCatching { release(allocation) }.exceptionOrNull()?.let(failure::addSuppressed)
    }
    return initialized.getOrThrow()
}

/** Prefer cached host reads; coherent visibility remains required in both paths. */
internal fun readbackMemoryProperties(memoryTypes: IntArray): Int {
    val coherent = VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
    val cached = coherent or VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT
    return if (memoryTypes.any { it and cached == cached }) cached else coherent
}

package me.snowmii.lumina.vk.accel

import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCopyAccelerationStructureInfoKHR
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkQueryPoolCreateInfo
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

/** Asks the GPU how small built acceleration structures could be, reusing query pools between batches. */
class CompactedSizeQueries(private val device: VkDevice) : AutoCloseable {
    class Batch internal constructor(internal val handle: Long, internal val capacity: Int) {
        internal var available = false
        internal var count = 0
    }

    private val batches = ArrayList<Batch>()

    /** Records the size queries for [structures], which must already be built and visible to builds. */
    fun record(command: VkCommandBuffer, structures: LongArray): Batch = MemoryStack.stackPush().use { stack ->
        val batch = acquire(structures.size, stack)
        batch.count = structures.size
        VK10.vkCmdResetQueryPool(command, batch.handle, 0, structures.size)
        AS.vkCmdWriteAccelerationStructuresPropertiesKHR(
            command, stack.longs(*structures),
            AS.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR, batch.handle, 0,
        )
        batch
    }

    /** Sizes in the order recorded. Call once, after the recording submission completed. */
    fun read(batch: Batch): LongArray {
        val sizes = LongArray(batch.count)
        try {
            VulkanMemory.checkVk(
                VK10.vkGetQueryPoolResults(
                    device, batch.handle, 0, sizes.size, sizes, Long.SIZE_BYTES.toLong(), VK10.VK_QUERY_RESULT_64_BIT,
                ),
                "vkGetQueryPoolResults",
            )
        } finally {
            batch.available = true
        }
        return sizes
    }

    private fun acquire(count: Int, stack: MemoryStack): Batch {
        var replace = -1
        for ((index, batch) in batches.withIndex()) {
            if (!batch.available) continue
            if (batch.capacity >= count) {
                batch.available = false
                return batch
            }
            if (replace < 0) replace = index
        }
        val capacity = VulkanMemory.nextPowerOfTwo(count.toLong()).toInt()
        val info = VkQueryPoolCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
            .queryType(AS.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR).queryCount(capacity)
        val output = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateQueryPool(device, info, null, output), "vkCreateQueryPool")
        val created = Batch(output[0], capacity)
        if (replace < 0) batches.add(created)
        else VK10.vkDestroyQueryPool(device, batches.set(replace, created).handle, null)
        return created
    }

    override fun close() {
        batches.forEach { VK10.vkDestroyQueryPool(device, it.handle, null) }
        batches.clear()
    }
}

/** Copies a built acceleration structure into [destination], sized from [CompactedSizeQueries]. */
fun VkCommandBuffer.compactAccelerationStructure(source: Long, destination: Long) {
    MemoryStack.stackPush().use { stack ->
        AS.vkCmdCopyAccelerationStructureKHR(
            this,
            VkCopyAccelerationStructureInfoKHR.calloc(stack)
                .sType(AS.VK_STRUCTURE_TYPE_COPY_ACCELERATION_STRUCTURE_INFO_KHR)
                .src(source).dst(destination)
                .mode(AS.VK_COPY_ACCELERATION_STRUCTURE_MODE_COMPACT_KHR),
        )
    }
}

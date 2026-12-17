package me.snowmii.lumina.vk.memory

import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaPoolCreateInfo
import org.lwjgl.util.vma.VmaStatistics
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkDevice

class GpuBufferPool(
    private val device: VkDevice,
    private val usage: Int,
    private val minAlignment: Long,
    name: String,
    blockSize: Long = 0L,
    private val sharedQueueFamilies: IntArray? = null,
) : AutoCloseable {
    private val vma = VulkanMemory.allocatorOf(device)
    private val bufferUsage = DeviceBuffer.deviceLocalUsage(usage, true)
    private val pool: Long = MemoryStack.stackPush().use { stack ->
        val probe = VkBufferCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
            .size(minAlignment).usage(bufferUsage)
        if (sharedQueueFamilies != null && sharedQueueFamilies.size >= 2) {
            probe.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                .pQueueFamilyIndices(stack.ints(*sharedQueueFamilies))
        } else {
            probe.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
        }
        val placement = VmaAllocationCreateInfo.calloc(stack)
            .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
            .requiredFlags(VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
        val type = stack.mallocInt(1)
        VulkanMemory.checkVk(
            Vma.vmaFindMemoryTypeIndexForBufferInfo(vma, probe, placement, type),
            "vmaFindMemoryTypeIndexForBufferInfo",
        )
        val info = VmaPoolCreateInfo.calloc(stack)
            .memoryTypeIndex(type[0])
            .minAllocationAlignment(minAlignment)
            .blockSize(blockSize)
        val pointer = stack.mallocPointer(1)
        VulkanMemory.checkVk(Vma.vmaCreatePool(vma, info, pointer), "vmaCreatePool")
        pointer[0].also { Vma.vmaSetPoolName(vma, it, name) }
    }
    private var liveSlices = 0

    fun allocate(size: Long, alignment: Long = 1L): Slice {
        require(size > 0L) { "size must be positive" }
        require(alignment <= minAlignment) { "alignment $alignment exceeds the pool's $minAlignment" }
        val slice = Slice(DeviceBuffer.createInPool(device, size, usage, pool, withinBudget = true, sharedQueueFamilies))
        liveSlices++
        return slice
    }

    internal fun memorySummary(): String = statistics {
        "${it.allocationBytes() shr 20}/${it.blockBytes() shr 20} MiB (${it.blockCount()} blocks)"
    }

    private inline fun <T> statistics(read: (VmaStatistics) -> T): T = MemoryStack.stackPush().use { stack ->
        val statistics = VmaStatistics.calloc(stack)
        Vma.vmaGetPoolStatistics(vma, pool, statistics)
        read(statistics)
    }

    override fun close() {
        check(liveSlices == 0) { "GPU buffer pool still has $liveSlices live buffers" }
        Vma.vmaDestroyPool(vma, pool)
    }

    inner class Slice internal constructor(val buffer: DeviceBuffer) : AutoCloseable {
        private var isLive = true
        private val address = buffer.deviceAddress(device)

        val size: Long get() = buffer.size()
        val handle: Long get() = buffer.handle()

        fun deviceAddress(): Long {
            check(isLive) { "GPU buffer pool slice is closed" }
            return address
        }

        override fun close() {
            if (!isLive) return
            isLive = false
            liveSlices--
            buffer.close()
        }
    }
}

package me.snowmii.lumina.engine

import me.snowmii.vklib.api.BufferRange
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanMemory
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDevice

/** Lazily-grown device-buffer chunks with first-fit logical ranges. */
internal class GpuBufferArena(
    private val device: VkDevice,
    private val physicalDevice: VkPhysicalDevice,
    private val chunkBytes: Long,
    private val usage: Int,
    private val deviceAddress: Boolean,
    private val maxReservedBytes: Long = Long.MAX_VALUE,
) : AutoCloseable {
    private val chunks = ArrayList<Chunk>()

    init {
        require(chunkBytes > 0L) { "chunkBytes must be positive" }
        require(maxReservedBytes >= chunkBytes) { "maxReservedBytes must fit one chunk" }
    }

    fun allocate(size: Long, alignment: Long = 1L): Slice {
        require(size > 0L) { "size must be positive" }
        for (chunk in chunks) {
            chunk.allocator.allocate(size, alignment)?.let { return Slice(chunk, it) }
        }
        val capacity = maxOf(chunkBytes, VulkanMemory.alignUp(size, alignment))
        check(reservedBytes() <= maxReservedBytes - capacity) {
            "GPU arena exhausted: requested=$size live=${liveBytes()} reserved=${reservedBytes()} cap=$maxReservedBytes"
        }
        val chunk = Chunk(
            DeviceBuffer.createDeviceLocal(device, physicalDevice, capacity, usage, deviceAddress),
            FirstFitSuballocator(capacity),
        )
        chunks += chunk
        return Slice(chunk, requireNotNull(chunk.allocator.allocate(size, alignment)))
    }

    fun liveBytes(): Long = chunks.sumOf { it.allocator.liveBytes() }
    fun reservedBytes(): Long = chunks.sumOf { it.buffer.size() }

    override fun close() {
        check(liveBytes() == 0L) { "GPU arena still has ${liveBytes()} live bytes" }
        chunks.forEach { it.buffer.destroy(device) }
        chunks.clear()
    }

    internal inner class Slice internal constructor(
        private val chunk: Chunk,
        private val allocation: FirstFitSuballocator.Allocation,
    ) : AutoCloseable {
        private var live = true
        val size: Long get() = allocation.size
        val offset: Long get() = allocation.offset
        val buffer: DeviceBuffer get() = chunk.buffer
        val handle: Long get() = chunk.buffer.handle()
        fun handle(): Long = handle
        fun deviceAddress(@Suppress("UNUSED_PARAMETER") device: VkDevice): Long = deviceAddress()
        fun destroy(@Suppress("UNUSED_PARAMETER") device: VkDevice) = close()
        val range: BufferRange get() {
            check(live) { "GPU arena slice is closed" }
            return BufferRange(chunk.buffer, allocation.offset, allocation.size)
        }

        fun deviceAddress(): Long {
            check(live) { "GPU arena slice is closed" }
            return chunk.buffer.deviceAddress(device) + allocation.offset
        }

        override fun close() {
            if (!live) return
            live = false
            chunk.allocator.free(allocation)
        }
    }

    internal class Chunk(
        val buffer: DeviceBuffer,
        val allocator: FirstFitSuballocator,
    )
}

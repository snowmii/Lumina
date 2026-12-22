package me.snowmii.lumina.vk.accel

import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCopyAccelerationStructureInfoKHR
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkQueryPoolCreateInfo
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

class AccelerationStructure private constructor(
    private val device: VkDevice,
    private var handle: Long,
    private val deviceAddress: Long,
) : AutoCloseable {
    fun handle(): Long = handle
    fun deviceAddress(): Long = deviceAddress

    override fun close() {
        val handleToDestroy = handle
        handle = 0L
        if (handleToDestroy != 0L) AS.vkDestroyAccelerationStructureKHR(device, handleToDestroy, null)
    }

    companion object {
        @JvmStatic
        fun create(device: VkDevice, storage: DeviceBuffer, type: Int, size: Long = storage.size()): AccelerationStructure {
            require(size in 1L..storage.size()) { "Acceleration structure size $size exceeds storage buffer ${storage.size()}" }
            return createOnHandle(device, storage.handle(), size, type)
        }

        @JvmStatic
        fun createOnHandle(
            device: VkDevice,
            bufferHandle: Long,
            size: Long,
            type: Int,
            offset: Long = 0L,
        ): AccelerationStructure {
            require(size > 0L) { "Acceleration structure size must be positive" }
            var handle = 0L
            try {
                return MemoryStack.stackPush().use { stack ->
                    val info = VkAccelerationStructureCreateInfoKHR.calloc(stack)
                        .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR)
                        .buffer(bufferHandle).offset(offset).size(size).type(type)
                    val out = stack.mallocLong(1)
                    VulkanMemory.checkVk(
                        AS.vkCreateAccelerationStructureKHR(device, info, null, out),
                        "vkCreateAccelerationStructureKHR",
                    )
                    handle = out[0]
                    val addrInfo = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
                        .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_DEVICE_ADDRESS_INFO_KHR)
                        .accelerationStructure(handle)
                    AccelerationStructure(device, handle, AS.vkGetAccelerationStructureDeviceAddressKHR(device, addrInfo))
                }
            } catch (failure: Throwable) {
                if (handle != 0L) AS.vkDestroyAccelerationStructureKHR(device, handle, null)
                throw failure
            }
        }
    }
}

class CompactedSizeQueries(private val device: VkDevice) : AutoCloseable {
    class Batch internal constructor(internal val handle: Long, internal val capacity: Int) {
        internal var available = false
        internal var count = 0
    }

    private val batches = ArrayList<Batch>()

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
        val out = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateQueryPool(device, info, null, out), "vkCreateQueryPool")
        val created = Batch(out[0], capacity)
        if (replace < 0) batches.add(created)
        else VK10.vkDestroyQueryPool(device, batches.set(replace, created).handle, null)
        return created
    }

    override fun close() {
        batches.forEach { VK10.vkDestroyQueryPool(device, it.handle, null) }
        batches.clear()
    }
}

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

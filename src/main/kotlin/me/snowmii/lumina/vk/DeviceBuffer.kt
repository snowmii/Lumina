package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/** Owns one Vulkan buffer and its dedicated memory allocation. */
class DeviceBuffer private constructor(
    private var buffer: Long,
    private var memory: Long,
    private val size: Long,
    private val deviceAddress: Boolean,
) {
    private var mappedAddress = 0L

    fun handle(): Long = buffer

    fun size(): Long = size

    fun deviceAddress(device: VkDevice): Long {
        check(deviceAddress) { "Buffer was not created with shader device address" }
        return MemoryStack.stackPush().use { stack ->
            val info = VkBufferDeviceAddressInfo.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO)
                .buffer(buffer)
            val address = VK12.vkGetBufferDeviceAddress(device, info)
            VulkanAlignments.requireAligned(
                address, VulkanAlignments.MIN_BUFFER_DEVICE_ADDRESS, "Buffer device address",
            )
            if (trackAddresses) liveAddresses[buffer] = AddressRange(address, size)
            address
        }
    }

    fun mapPersistently(device: VkDevice): Long {
        if (mappedAddress != 0L) return mappedAddress
        check(memory != 0L) { "Buffer has no memory bound" }
        val mapped = MemoryUtil.memAllocPointer(1)
        try {
            VulkanMemory.checkVk(VK10.vkMapMemory(device, memory, 0L, size, 0, mapped), "vkMapMemory")
            mappedAddress = mapped[0]
            return mappedAddress
        } finally {
            MemoryUtil.memFree(mapped)
        }
    }

    fun isMapped(): Boolean = mappedAddress != 0L

    fun mappedAddress(): Long = mappedAddress

    fun write(device: VkDevice, data: ByteBuffer) = write(device, 0L, data)

    fun write(device: VkDevice, offset: Long, data: ByteBuffer) {
        val bytes = data.remaining().toLong()
        require(offset >= 0L && offset <= size - bytes) { "Upload exceeds buffer range" }
        if (mappedAddress != 0L) {
            MemoryUtil.memCopy(MemoryUtil.memAddress(data), mappedAddress + offset, bytes)
            return
        }
        val mapped = MemoryUtil.memAllocPointer(1)
        var mappedMemory = false
        try {
            VulkanMemory.checkVk(VK10.vkMapMemory(device, memory, offset, bytes, 0, mapped), "vkMapMemory")
            mappedMemory = true
            MemoryUtil.memCopy(MemoryUtil.memAddress(data), mapped[0], bytes)
        } finally {
            if (mappedMemory) VK10.vkUnmapMemory(device, memory)
            MemoryUtil.memFree(mapped)
        }
    }

    fun read(device: VkDevice, destination: ByteBuffer) {
        val bytes = destination.remaining().toLong()
        require(bytes <= size) { "Read exceeds buffer range" }
        if (mappedAddress != 0L) {
            MemoryUtil.memCopy(mappedAddress, MemoryUtil.memAddress(destination), bytes)
            return
        }
        MemoryStack.stackPush().use { stack ->
            val mapped = stack.mallocPointer(1)
            VulkanMemory.checkVk(VK10.vkMapMemory(device, memory, 0L, bytes, 0, mapped), "vkMapMemory")
            try {
                MemoryUtil.memCopy(mapped[0], MemoryUtil.memAddress(destination), bytes)
            } finally {
                VK10.vkUnmapMemory(device, memory)
            }
        }
    }

    fun destroy(device: VkDevice) {
        val bufferToDestroy = buffer
        val memoryToFree = memory
        val addressToUnmap = mappedAddress
        buffer = 0L
        memory = 0L
        mappedAddress = 0L
        if (addressToUnmap != 0L && memoryToFree != 0L) VK10.vkUnmapMemory(device, memoryToFree)
        if (bufferToDestroy != 0L) {
            VK10.vkDestroyBuffer(device, bufferToDestroy, null)
            val range = if (trackAddresses) liveAddresses.remove(bufferToDestroy) else null
            if (range != null) {
                destroyedAddresses.addFirst(range)
                while (destroyedAddresses.size > ADDRESS_HISTORY_LIMIT) destroyedAddresses.pollLast()
            }
        }
        if (memoryToFree != 0L) {
            GpuMemoryLedger.release(memoryToFree)
            VK10.vkFreeMemory(device, memoryToFree, null)
        }
    }

    private class AddressRange(val address: Long, val size: Long)

    companion object {
        private const val MIN_BUFFER_SIZE = 256L
        private const val ADDRESS_HISTORY_LIMIT = 256
        private val trackAddresses = java.lang.Boolean.getBoolean("lumina.debug.deviceFault")
        private val liveAddresses = ConcurrentHashMap<Long, AddressRange>()
        private val destroyedAddresses = ConcurrentLinkedDeque<AddressRange>()

        @JvmStatic
        fun describeAddress(address: Long): String {
            if (!trackAddresses) return "address tracking off"
            var below: AddressRange? = null
            for (range in liveAddresses.values) {
                if (java.lang.Long.compareUnsigned(range.address, address) > 0) continue
                if (java.lang.Long.compareUnsigned(address - range.address, range.size) < 0) {
                    return "inside live buffer 0x${java.lang.Long.toHexString(range.address)} size ${range.size}"
                }
                if (below == null || java.lang.Long.compareUnsigned(range.address, below.address) > 0) below = range
            }
            for (range in destroyedAddresses) {
                if (java.lang.Long.compareUnsigned(address - range.address, range.size) < 0) {
                    return "inside DESTROYED buffer 0x${java.lang.Long.toHexString(range.address)} size ${range.size}"
                }
            }
            val outside = "outside ${liveAddresses.size} live buffers"
            if (below == null) return outside
            val distance = address - below.address - below.size
            return "$outside; nearest below 0x${java.lang.Long.toHexString(below.address)} size ${below.size}, " +
                "past its end by 0x${java.lang.Long.toHexString(distance)}"
        }

        @JvmStatic
        fun createStaging(device: VkDevice, physicalDevice: VkPhysicalDevice, size: Long): DeviceBuffer {
            val staging = createHostTransfer(
                device, physicalDevice, maxOf(size, MIN_BUFFER_SIZE), VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                preferCached = false,
            )
            try {
                staging.mapPersistently(device)
                return staging
            } catch (failure: Throwable) {
                staging.destroy(device)
                throw failure
            }
        }

        @JvmStatic
        fun createHostTransfer(
            device: VkDevice,
            physicalDevice: VkPhysicalDevice,
            size: Long,
            usage: Int,
            preferCached: Boolean,
        ): DeviceBuffer = create(
            device, physicalDevice, size, usage,
            VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
            deviceAddress = false, preferNonLocal = true,
            preferredProperties = if (preferCached) VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT else 0,
        )

        @JvmStatic
        fun createDeviceLocal(
            device: VkDevice,
            physicalDevice: VkPhysicalDevice,
            size: Long,
            usage: Int,
            deviceAddress: Boolean,
        ): DeviceBuffer {
            var resolvedUsage = usage or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
            if (deviceAddress) resolvedUsage = resolvedUsage or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
            return create(
                device, physicalDevice, maxOf(size, MIN_BUFFER_SIZE), resolvedUsage,
                VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, deviceAddress,
            )
        }

        @JvmStatic
        fun create(
            device: VkDevice,
            physicalDevice: VkPhysicalDevice,
            size: Long,
            usage: Int,
            memoryProperties: Int,
            deviceAddress: Boolean,
        ): DeviceBuffer = create(device, physicalDevice, size, usage, memoryProperties, deviceAddress, false, 0)

        private fun create(
            device: VkDevice,
            physicalDevice: VkPhysicalDevice,
            size: Long,
            usage: Int,
            memoryProperties: Int,
            deviceAddress: Boolean,
            preferNonLocal: Boolean,
            preferredProperties: Int,
        ): DeviceBuffer {
            require(!deviceAddress || usage and VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT != 0) {
                "deviceAddress=true requires VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT in usage"
            }

            val bufferInfo = VkBufferCreateInfo.calloc()
            val requirements = VkMemoryRequirements.calloc()
            val allocateInfo = VkMemoryAllocateInfo.calloc()
            val allocateFlags = if (deviceAddress) VkMemoryAllocateFlagsInfo.calloc() else null
            var createdBuffer = 0L
            var allocatedMemory = 0L
            try {
                bufferInfo.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(size).usage(usage).sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)

                val bufferHandle = MemoryUtil.memAllocLong(1)
                try {
                    VulkanMemory.checkVk(VK10.vkCreateBuffer(device, bufferInfo, null, bufferHandle), "vkCreateBuffer")
                    createdBuffer = bufferHandle[0]
                    VK10.vkGetBufferMemoryRequirements(device, createdBuffer, requirements)

                    allocateInfo.sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                        .allocationSize(requirements.size())
                        .memoryTypeIndex(VulkanMemory.findMemoryType(
                            physicalDevice, requirements.memoryTypeBits(), memoryProperties,
                            preferNonLocal, preferredProperties,
                        ))
                    if (allocateFlags != null) {
                        allocateFlags.sType(VK12.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO)
                            .flags(VK12.VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT)
                        allocateInfo.pNext(allocateFlags.address())
                    }

                    val memoryHandle = MemoryUtil.memAllocLong(1)
                    try {
                        VulkanMemory.checkVk(
                            VK10.vkAllocateMemory(device, allocateInfo, null, memoryHandle), "vkAllocateMemory",
                        )
                        allocatedMemory = memoryHandle[0]
                        GpuMemoryLedger.record(allocatedMemory, requirements.size(), physicalDevice, allocateInfo.memoryTypeIndex())
                        VulkanMemory.checkVk(
                            VK10.vkBindBufferMemory(device, createdBuffer, allocatedMemory, 0L), "vkBindBufferMemory",
                        )
                        return DeviceBuffer(createdBuffer, allocatedMemory, size, deviceAddress)
                    } finally {
                        MemoryUtil.memFree(memoryHandle)
                    }
                } finally {
                    MemoryUtil.memFree(bufferHandle)
                }
            } catch (failure: Throwable) {
                if (createdBuffer != 0L) VK10.vkDestroyBuffer(device, createdBuffer, null)
                if (allocatedMemory != 0L) {
                    GpuMemoryLedger.release(allocatedMemory)
                    VK10.vkFreeMemory(device, allocatedMemory, null)
                }
                throw failure
            } finally {
                allocateFlags?.free()
                allocateInfo.free()
                requirements.free()
                bufferInfo.free()
            }
        }
    }
}

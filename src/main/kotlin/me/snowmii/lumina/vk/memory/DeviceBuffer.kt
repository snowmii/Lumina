package me.snowmii.lumina.vk.memory

import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo
import org.lwjgl.vulkan.VkDevice
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

class DeviceBuffer private constructor(
    private val vma: Long,
    private var buffer: Long,
    private var allocation: Long,
    private val size: Long,
    private val deviceAddress: Boolean,
    private var mapped: ByteBuffer?,
) : AutoCloseable {
    fun handle(): Long = buffer

    fun size(): Long = size

    /** A little-endian view of [length] mapped bytes from [offset]; bounds are enforced by the buffer. */
    fun mapped(offset: Long = 0L, length: Long = size - offset): ByteBuffer {
        val whole = checkNotNull(mapped) { "Buffer is not host-mapped" }
        return whole.slice(Math.toIntExact(offset), Math.toIntExact(length)).order(ByteOrder.LITTLE_ENDIAN)
    }

    fun deviceAddress(device: VkDevice): Long {
        check(deviceAddress) { "Buffer was not created with shader device address" }
        return MemoryStack.stackPush().use { stack ->
            val info = VkBufferDeviceAddressInfo.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO)
                .buffer(buffer)
            val address = VK12.vkGetBufferDeviceAddress(device, info)
            if (trackAddresses) liveAddresses[buffer] = AddressRange(address, size)
            address
        }
    }

    fun write(data: ByteBuffer, offset: Long = 0L) {
        val bytes = data.remaining().toLong()
        require(offset >= 0L && offset <= size - bytes) { "Upload exceeds buffer range" }
        mapped(offset, bytes).put(data.duplicate())
    }

    fun read(destination: ByteBuffer) {
        val bytes = destination.remaining().toLong()
        require(bytes <= size) { "Read exceeds buffer range" }
        destination.duplicate().put(mapped(0L, bytes))
    }

    override fun close() {
        val bufferToDestroy = buffer
        val allocationToFree = allocation
        buffer = 0L
        allocation = 0L
        if (mapped != null && allocationToFree != 0L) Vma.vmaUnmapMemory(vma, allocationToFree)
        mapped = null
        if (bufferToDestroy != 0L && trackAddresses) {
            liveAddresses.remove(bufferToDestroy)?.let { range ->
                destroyedAddresses.addFirst(range)
                while (destroyedAddresses.size > ADDRESS_HISTORY_LIMIT) destroyedAddresses.pollLast()
            }
        }
        if (allocationToFree != 0L) GpuMemoryLedger.release(allocationToFree)
        if (bufferToDestroy != 0L || allocationToFree != 0L) Vma.vmaDestroyBuffer(vma, bufferToDestroy, allocationToFree)
    }

    private class AddressRange(val address: Long, val size: Long)

    companion object {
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
        fun createStaging(device: VkDevice, size: Long): DeviceBuffer =
            createHostVisible(device, size, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)

        @JvmStatic
        fun createHostVisible(
            device: VkDevice,
            size: Long,
            usage: Int,
            preferCached: Boolean = false,
            deviceAddress: Boolean = false,
        ): DeviceBuffer = create(
            device, size,
            usage or if (deviceAddress) VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT else 0,
            deviceAddress,
            Placement(
                usage = Vma.VMA_MEMORY_USAGE_AUTO_PREFER_HOST,
                flags = Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT or
                    if (preferCached) Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT
                    else Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT,
                required = VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                preferred = if (preferCached) VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT else 0,
            ),
        )

        @JvmStatic
        @JvmOverloads
        fun createDeviceLocal(
            device: VkDevice,
            size: Long,
            usage: Int,
            deviceAddress: Boolean,
            sharedQueueFamilies: IntArray? = null,
        ): DeviceBuffer = create(
            device, size, deviceLocalUsage(usage, deviceAddress), deviceAddress,
            Placement(
                usage = Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE,
                required = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            ),
            sharedQueueFamilies,
        )

        internal fun createInPool(
            device: VkDevice,
            size: Long,
            usage: Int,
            pool: Long,
            withinBudget: Boolean,
            sharedQueueFamilies: IntArray? = null,
        ): DeviceBuffer = create(
            device, size, deviceLocalUsage(usage, true), deviceAddress = true,
            Placement(flags = if (withinBudget) Vma.VMA_ALLOCATION_CREATE_WITHIN_BUDGET_BIT else 0, pool = pool),
            sharedQueueFamilies,
        )

        internal fun deviceLocalUsage(usage: Int, deviceAddress: Boolean): Int =
            usage or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
                if (deviceAddress) VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT else 0

        private class Placement(
            val usage: Int = Vma.VMA_MEMORY_USAGE_UNKNOWN,
            val flags: Int = 0,
            val required: Int = 0,
            val preferred: Int = 0,
            val pool: Long = 0L,
        )

        private fun create(
            device: VkDevice,
            size: Long,
            usage: Int,
            deviceAddress: Boolean,
            placement: Placement,
            sharedQueueFamilies: IntArray? = null,
        ): DeviceBuffer = MemoryStack.stackPush().use { stack ->
            require(size > 0L) { "Buffer size must be positive" }
            val vma = VulkanMemory.allocatorOf(device)
            val bufferInfo = VkBufferCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(size).usage(usage)
            if (sharedQueueFamilies != null && sharedQueueFamilies.size >= 2) {
                bufferInfo.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                    .pQueueFamilyIndices(stack.ints(*sharedQueueFamilies))
            } else {
                bufferInfo.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            }
            val allocationInfo = VmaAllocationCreateInfo.calloc(stack).usage(placement.usage).flags(placement.flags)
                .requiredFlags(placement.required).preferredFlags(placement.preferred).pool(placement.pool)
            val buffer = stack.mallocLong(1)
            val allocation = stack.mallocPointer(1)
            val info = VmaAllocationInfo.calloc(stack)
            VulkanMemory.checkVk(
                Vma.vmaCreateBuffer(vma, bufferInfo, allocationInfo, buffer, allocation, info),
                "vmaCreateBuffer",
            )
            GpuMemoryLedger.record(vma, allocation[0], info.size(), info.memoryType())
            val mapped = if (info.pMappedData() != 0L && size <= Int.MAX_VALUE) map(vma, allocation[0], size, stack) else null
            DeviceBuffer(vma, buffer[0], allocation[0], size, deviceAddress, mapped)
        }

        private fun map(vma: Long, allocation: Long, size: Long, stack: MemoryStack): ByteBuffer {
            val pointer = stack.mallocPointer(1)
            VulkanMemory.checkVk(Vma.vmaMapMemory(vma, allocation, pointer), "vmaMapMemory")
            return pointer.getByteBuffer(Math.toIntExact(size))
        }
    }
}

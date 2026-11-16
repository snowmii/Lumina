package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR
import org.lwjgl.vulkan.VkDevice

class AccelerationStructure private constructor(
    private val device: VkDevice,
    private var handle: Long,
    private val deviceAddress: Long,
) : AutoCloseable {
    fun handle(): Long = handle

    fun deviceAddress(): Long = deviceAddress

    override fun close() = destroy()

    fun destroy() {
        val handleToDestroy = handle
        handle = 0L
        if (handleToDestroy != 0L) {
            KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device, handleToDestroy, null)
        }
    }

    companion object {
        @JvmStatic
        fun createOnRange(device: VkDevice, storage: BufferRange, type: Int): AccelerationStructure =
            createOnRange(device, storage.buffer, storage.offset, storage.size, type)

        @JvmStatic
        fun createOnRange(device: VkDevice, storage: DeviceBuffer, offset: Long, size: Long, type: Int): AccelerationStructure {
            require(offset >= 0L && size > 0L && offset <= storage.size() - size) {
                "Acceleration structure range exceeds storage buffer"
            }
            VulkanAlignments.requireAligned(
                offset, VulkanAlignments.MIN_ACCELERATION_STRUCTURE_STORAGE, "Acceleration structure storage offset",
            )
            var handle = 0L
            try {
                return MemoryStack.stackPush().use { stack ->
                    val info = VkAccelerationStructureCreateInfoKHR.calloc(stack)
                        .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR)
                        .buffer(storage.handle()).offset(offset).size(size).type(type)
                    val handleOut = stack.mallocLong(1)
                    VulkanMemory.checkVk(
                        KHRAccelerationStructure.vkCreateAccelerationStructureKHR(device, info, null, handleOut),
                        "vkCreateAccelerationStructureKHR",
                    )
                    handle = handleOut[0]
                    val addressInfo = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
                        .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_DEVICE_ADDRESS_INFO_KHR)
                        .accelerationStructure(handle)
                    AccelerationStructure(
                        device, handle, KHRAccelerationStructure.vkGetAccelerationStructureDeviceAddressKHR(device, addressInfo),
                    )
                }
            } catch (failure: Throwable) {
                if (handle != 0L) KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device, handle, null)
                throw failure
            }
        }
    }
}

package me.snowmii.lumina.vk.accel

import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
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

    override fun close() {
        val handleToDestroy = handle
        handle = 0L
        if (handleToDestroy != 0L) {
            KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device, handleToDestroy, null)
        }
    }

    companion object {
        @JvmStatic
        fun create(device: VkDevice, storage: DeviceBuffer, type: Int, size: Long = storage.size()): AccelerationStructure {
            require(size in 1L..storage.size()) { "Acceleration structure size $size exceeds storage buffer ${storage.size()}" }
            return createOnHandle(device, storage.handle(), size, type)
        }

        @JvmStatic
        fun createOnHandle(device: VkDevice, bufferHandle: Long, size: Long, type: Int): AccelerationStructure {
            require(size > 0L) { "Acceleration structure size must be positive" }
            var handle = 0L
            try {
                return MemoryStack.stackPush().use { stack ->
                    val info = VkAccelerationStructureCreateInfoKHR.calloc(stack)
                        .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR)
                        .buffer(bufferHandle).offset(0L).size(size).type(type)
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
                        device,
                        handle,
                        KHRAccelerationStructure.vkGetAccelerationStructureDeviceAddressKHR(device, addressInfo),
                    )
                }
            } catch (failure: Throwable) {
                if (handle != 0L) KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device, handle, null)
                throw failure
            }
        }
    }
}

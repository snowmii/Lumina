package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice

@JvmRecord
data class VulkanAlignments(
    val accelerationStructureStorage: Long,
    val scratch: Long,
    val instanceData: Long,
    val bufferDeviceAddress: Long,
) {
    init {
        requirePowerOfTwo(accelerationStructureStorage, "accelerationStructureStorage")
        requirePowerOfTwo(scratch, "scratch")
        requirePowerOfTwo(instanceData, "instanceData")
        requirePowerOfTwo(bufferDeviceAddress, "bufferDeviceAddress")
    }

    fun requireAccelerationStructureStorageOffset(offset: Long) {
        requireAligned(offset, accelerationStructureStorage, "Acceleration structure storage offset")
    }

    fun requireScratchAddress(address: Long) {
        requireAligned(address, scratch, "Acceleration structure scratch address")
    }

    fun requireInstanceDataAddress(address: Long) {
        requireAligned(address, instanceData, "Acceleration structure instance data address")
    }

    companion object {
        const val MIN_ACCELERATION_STRUCTURE_STORAGE = 256L
        const val MIN_INSTANCE_DATA = 16L
        const val MIN_BUFFER_DEVICE_ADDRESS = 8L

        @JvmStatic
        fun query(device: VkDevice, physicalDevice: VkPhysicalDevice): VulkanAlignments {
            val addressUsage = VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
            val asStorage = bufferAlignment(
                device,
                KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or addressUsage,
            )
            val buildInput = bufferAlignment(
                device,
                KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or addressUsage,
            )
            val address = bufferAlignment(device, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or addressUsage)
            return VulkanAlignments(
                maxOf(MIN_ACCELERATION_STRUCTURE_STORAGE, asStorage),
                VulkanMemory.minAccelerationStructureScratchOffsetAlignment(physicalDevice).toLong(),
                maxOf(MIN_INSTANCE_DATA, buildInput),
                maxOf(MIN_BUFFER_DEVICE_ADDRESS, address),
            )
        }

        @JvmStatic
        fun requireAligned(value: Long, alignment: Long, label: String) {
            requirePowerOfTwo(alignment, "alignment")
            require(value and (alignment - 1L) == 0L) { "$label must be aligned to $alignment bytes" }
        }

        private fun bufferAlignment(device: VkDevice, usage: Int): Long = MemoryStack.stackPush().use { stack ->
            val info = VkBufferCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(256L)
                .usage(usage)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            val out = stack.mallocLong(1)
            VulkanMemory.checkVk(VK10.vkCreateBuffer(device, info, null, out), "vkCreateBuffer")
            val buffer = out[0]
            try {
                val requirements = VkMemoryRequirements.calloc(stack)
                VK10.vkGetBufferMemoryRequirements(device, buffer, requirements)
                requirements.alignment()
            } finally {
                VK10.vkDestroyBuffer(device, buffer, null)
            }
        }

        private fun requirePowerOfTwo(value: Long, label: String) {
            require(value > 0L && value and (value - 1L) == 0L) { "$label must be a positive power of two" }
        }
    }
}

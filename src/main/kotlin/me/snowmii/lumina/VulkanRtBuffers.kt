package me.snowmii.lumina

import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import java.nio.ByteBuffer

internal object VulkanRtBuffers {
	fun findMemoryType(physicalDevice: VkPhysicalDevice, typeFilter: Int, properties: Int): Int {
		val memoryProperties = VkPhysicalDeviceMemoryProperties.calloc()
		try {
			VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties)
			for (index in 0 until memoryProperties.memoryTypeCount()) {
				if (typeFilter and (1 shl index) != 0 &&
					memoryProperties.memoryTypes(index).propertyFlags() and properties == properties
				) {
					return index
				}
			}
			error("No suitable Vulkan memory type")
		} finally {
			memoryProperties.free()
		}
	}

	class DeviceBuffer private constructor(
		val handle: Long,
		private val memory: Long,
		val size: Long,
	) : AutoCloseable {
		fun write(device: VkDevice, data: ByteBuffer) {
			require(data.remaining().toLong() <= size) { "Upload exceeds buffer size" }
			val mapped = MemoryUtil.memAllocPointer(1)
			try {
				checkVk(VK10.vkMapMemory(device, memory, 0, data.remaining().toLong(), 0, mapped), "vkMapMemory")
				MemoryUtil.memCopy(MemoryUtil.memAddress(data), mapped.get(0), data.remaining().toLong())
				VK10.vkUnmapMemory(device, memory)
			} finally {
				MemoryUtil.memFree(mapped)
			}
		}

		fun destroy(device: VkDevice) {
			VK10.vkDestroyBuffer(device, handle, null)
			VK10.vkFreeMemory(device, memory, null)
		}

		override fun close() = Unit

		companion object {
			fun create(
				device: VkDevice,
				physicalDevice: VkPhysicalDevice,
				size: Long,
				usage: Int,
				properties: Int,
				deviceAddress: Boolean = false,
			): DeviceBuffer {
				val bufferInfo = VkBufferCreateInfo.calloc()
				val requirements = VkMemoryRequirements.calloc()
				val allocateInfo = VkMemoryAllocateInfo.calloc()
				val allocateFlags = if (deviceAddress) VkMemoryAllocateFlagsInfo.calloc() else null
				return try {
					bufferInfo.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
					bufferInfo.size(size)
					bufferInfo.usage(usage)
					bufferInfo.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
					val buffer = MemoryUtil.memAllocLong(1)
					try {
						checkVk(VK10.vkCreateBuffer(device, bufferInfo, null, buffer), "vkCreateBuffer")
						VK10.vkGetBufferMemoryRequirements(device, buffer.get(0), requirements)
						allocateInfo.sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
						allocateInfo.allocationSize(requirements.size())
						allocateInfo.memoryTypeIndex(findMemoryType(physicalDevice, requirements.memoryTypeBits(), properties))
						if (allocateFlags != null) {
							allocateFlags.sType(VK12.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO)
							allocateFlags.flags(VK12.VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT)
							allocateInfo.pNext(allocateFlags.address())
						}
						val memory = MemoryUtil.memAllocLong(1)
						try {
							checkVk(VK10.vkAllocateMemory(device, allocateInfo, null, memory), "vkAllocateMemory")
							checkVk(VK10.vkBindBufferMemory(device, buffer.get(0), memory.get(0), 0), "vkBindBufferMemory")
							DeviceBuffer(buffer.get(0), memory.get(0), requirements.size())
						} finally {
							MemoryUtil.memFree(memory)
						}
					} finally {
						MemoryUtil.memFree(buffer)
					}
				} finally {
					allocateFlags?.free()
					allocateInfo.free()
					requirements.free()
					bufferInfo.free()
				}
			}
		}
	}

	fun checkVk(result: Int, label: String) {
		if (result != VK10.VK_SUCCESS) {
			throw IllegalStateException("$label failed with VkResult $result")
		}
	}

}

internal const val HW_SUN_SETTINGS_SIZE = 192

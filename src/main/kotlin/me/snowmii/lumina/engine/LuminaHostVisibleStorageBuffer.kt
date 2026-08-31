package me.snowmii.lumina.engine

import me.snowmii.vklib.api.VulkanMemory
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice

/**
 * Small coherent SSBO owned by Lumina. Caller must finish GPU work before [mapRead].
 * Kept local because vk-lib's DeviceBuffer intentionally has no readback API.
 */
internal class LuminaHostVisibleStorageBuffer(
	private val device: VkDevice,
	physicalDevice: VkPhysicalDevice,
	private val byteSize: Long,
) : AutoCloseable {
	private var buffer = 0L
	private var memory = 0L

	init {
		require(byteSize > 0L && byteSize % Int.SIZE_BYTES == 0L)
		val bufferInfo = VkBufferCreateInfo.calloc()
		val requirements = VkMemoryRequirements.calloc()
		val allocateInfo = VkMemoryAllocateInfo.calloc()
		var createdBuffer = 0L
		var allocatedMemory = 0L
		try {
			bufferInfo.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
				.size(byteSize)
				.usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
			val bufferHandle = MemoryUtil.memAllocLong(1)
			try {
				VulkanMemory.checkVk(VK10.vkCreateBuffer(device, bufferInfo, null, bufferHandle), "vkCreateBuffer")
				createdBuffer = bufferHandle.get(0)
				VK10.vkGetBufferMemoryRequirements(device, createdBuffer, requirements)
				allocateInfo.sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
					.allocationSize(requirements.size())
					.memoryTypeIndex(
						VulkanMemory.findMemoryType(
							physicalDevice,
							requirements.memoryTypeBits(),
							VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
						)
					)
				val memoryHandle = MemoryUtil.memAllocLong(1)
				try {
					VulkanMemory.checkVk(VK10.vkAllocateMemory(device, allocateInfo, null, memoryHandle), "vkAllocateMemory")
					allocatedMemory = memoryHandle.get(0)
					VulkanMemory.checkVk(
						VK10.vkBindBufferMemory(device, createdBuffer, allocatedMemory, 0L),
						"vkBindBufferMemory",
					)
					buffer = createdBuffer
					memory = allocatedMemory
				} finally {
					MemoryUtil.memFree(memoryHandle)
				}
			} finally {
				MemoryUtil.memFree(bufferHandle)
			}
		} catch (failure: Throwable) {
			if (createdBuffer != 0L) VK10.vkDestroyBuffer(device, createdBuffer, null)
			if (allocatedMemory != 0L) VK10.vkFreeMemory(device, allocatedMemory, null)
			throw failure
		} finally {
			allocateInfo.free()
			requirements.free()
			bufferInfo.free()
		}
	}

	fun handle(): Long = buffer
	fun size(): Long = byteSize

	/** Map coherent contents into a detached IntArray. Caller owns GPU synchronization. */
	fun mapRead(): IntArray {
		check(buffer != 0L) { "buffer is destroyed" }
		val mapped = MemoryUtil.memAllocPointer(1)
		var mappedMemory = false
		try {
			VulkanMemory.checkVk(VK10.vkMapMemory(device, memory, 0L, byteSize, 0, mapped), "vkMapMemory")
			mappedMemory = true
			val values = IntArray((byteSize / Int.SIZE_BYTES).toInt())
			MemoryUtil.memByteBuffer(mapped.get(0), byteSize.toInt()).asIntBuffer().get(values)
			return values
		} finally {
			if (mappedMemory) VK10.vkUnmapMemory(device, memory)
			MemoryUtil.memFree(mapped)
		}
	}

	override fun close() = destroy()

	fun destroy() {
		val bufferToDestroy = buffer
		val memoryToFree = memory
		buffer = 0L
		memory = 0L
		if (bufferToDestroy != 0L) VK10.vkDestroyBuffer(device, bufferToDestroy, null)
		if (memoryToFree != 0L) VK10.vkFreeMemory(device, memoryToFree, null)
	}
}

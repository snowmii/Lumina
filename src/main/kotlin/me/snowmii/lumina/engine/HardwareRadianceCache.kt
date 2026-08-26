package me.snowmii.lumina.engine

import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferMemoryBarrier
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice

/** Previous-frame lit-surface cache. Ambient traces one ray; cache misses contribute no GI. */
internal class HardwareRadianceCache(context: VulkanContext) : AutoCloseable {
	companion object {
		const val CAPACITY = 65_536
		const val ENTRY_BYTES = 64 // ivec4 + 3 vec4 in radiance_cache.glsl
		const val BUFFER_BYTES = CAPACITY.toLong() * ENTRY_BYTES
	}

	private val device: VkDevice = context.requireVkDevice()
	private val buffers = Array(2) {
		DeviceBuffer.createDeviceLocal(
			device,
			context.requireVkPhysicalDevice(),
			BUFFER_BYTES,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
			false,
		)
	}
	private var writeIndex = 0
	private var initialized = false
	private var invalidated = true

	fun readHandle(): Long = buffers[1 - writeIndex].handle()
	fun writeHandle(): Long = buffers[writeIndex].handle()

	/** Make prior role writes visible. Buffers retain entries and swap read/write roles each frame. */
	fun beginFrame(commandBuffer: VkCommandBuffer) {
		if (invalidated) {
			if (initialized) {
				barrier(
					commandBuffer,
					buffers.indices,
					VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
					VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
					VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				)
			}
			buffers.forEach { VK10.vkCmdFillBuffer(commandBuffer, it.handle(), 0L, it.size(), 0) }
			barrier(
				commandBuffer,
				buffers.indices,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
			)
			initialized = true
			invalidated = false
			return
		}

		barrier(
			commandBuffer,
			buffers.indices,
			VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
			VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
			VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
			VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
		)
	}

	private fun barrier(
		commandBuffer: VkCommandBuffer,
		indices: Iterable<Int>,
		srcStage: Int,
		dstStage: Int,
		srcAccess: Int,
		dstAccess: Int,
	) {
		MemoryStack.stackPush().use { stack ->
			val selected = indices.toList()
			val barriers = VkBufferMemoryBarrier.calloc(selected.size, stack)
			selected.forEachIndexed { i, index ->
				barriers[i]
					.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
					.srcAccessMask(srcAccess)
					.dstAccessMask(dstAccess)
					.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.buffer(buffers[index].handle())
					.offset(0L)
					.size(VK10.VK_WHOLE_SIZE)
			}
			VK10.vkCmdPipelineBarrier(commandBuffer, srcStage, dstStage, 0, null, barriers, null)
		}
	}

	fun swap() {
		writeIndex = 1 - writeIndex
	}

	fun invalidate() {
		invalidated = true
	}

	override fun close() {
		buffers.forEach { it.destroy(device) }
	}
}

package me.snowmii.lumina.engine

import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkBufferMemoryBarrier
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice

/**
 * GPU-only giver/taker storage. Tables retain read/write roles between frames;
 * invalidation clears both roles before either can be consumed again.
 */
internal class HardwareGiverTakerGiState(private val context: VulkanContext) : AutoCloseable {
	private val device: VkDevice = context.requireVkDevice()
	private val contextPhysicalDevice = context.requireVkPhysicalDevice()
	private var accumulation: DeviceBuffer? = null
	private var accumulationWidth = 0
	private var accumulationHeight = 0
	private val buffers = Array(2) {
		DeviceBuffer.createDeviceLocal(
			device,
			context.requireVkPhysicalDevice(),
			HardwareGiverTakerGiLayout.PRIMARY_TABLE_BYTES,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
				VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
			false,
		)
	}
	private val controlDebug = LuminaHostVisibleStorageBuffer(
		device,
		contextPhysicalDevice,
		HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES.toLong(),
	)
	/** Three host-visible slots prevent a new frame's upload from overwriting in-flight work. */
	private val sourceChangeBuffers = Array(3) {
		DeviceBuffer.create(
			device,
			contextPhysicalDevice,
			HardwareGiverTakerGiLayout.SOURCE_CHANGE_BUFFER_BYTES,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
			VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
			false,
		)
	}
	private val sourceChangeUpload = MemoryUtil.memAlloc(HardwareGiverTakerGiLayout.SOURCE_CHANGE_BUFFER_BYTES.toInt())
	private var sourceChangeIndex = 0
	private var writeIndex = 0
	private var initialized = false
	private var invalidated = true
	private val hostCounters = HardwareGiverTakerGiHostCounters()

	fun primaryReadHandle(): Long = buffers[1 - writeIndex].handle()
	fun primaryWriteHandle(): Long = buffers[writeIndex].handle()
	fun controlDebugHandle(): Long = controlDebug.handle()
	fun sourceChangesHandle(): Long = sourceChangeBuffers[sourceChangeIndex].handle()

	/** Upload compact section records into next host-visible frame slot. */
	fun uploadSourceChanges(changes: GiverTakerSourceChanges) {
		require(!changes.overflow) { "overflow must hard-invalidate GI before upload" }
		require(changes.sectionKeys.size <= GIVER_TAKER_SOURCE_CHANGE_CAPACITY)
		sourceChangeIndex = (sourceChangeIndex + 1) % sourceChangeBuffers.size
		sourceChangeUpload.clear()
		repeat(sourceChangeUpload.capacity() / Int.SIZE_BYTES) { sourceChangeUpload.putInt(0) }
		sourceChangeUpload.flip()
		sourceChangeUpload.putInt(0, changes.sectionKeys.size)
		changes.sectionKeys.forEachIndexed { index, key ->
			val offset = HardwareGiverTakerGiLayout.SOURCE_CHANGE_HEADER_BYTES +
				index * HardwareGiverTakerGiLayout.SOURCE_CHANGE_STRIDE_BYTES
			sourceChangeUpload.putInt(offset, net.minecraft.core.SectionPos.x(key))
			sourceChangeUpload.putInt(offset + 4, net.minecraft.core.SectionPos.y(key))
			sourceChangeUpload.putInt(offset + 8, net.minecraft.core.SectionPos.z(key))
		}
		sourceChangeBuffers[sourceChangeIndex].write(device, sourceChangeUpload)
	}

	/** Host writes are coherent; this orders them before maintenance shader reads. */
	fun barrierSourceChanges(commandBuffer: VkCommandBuffer) {
		MemoryStack.stackPush().use { stack ->
			val barrier = VkBufferMemoryBarrier.calloc(1, stack)
			barrier[0].sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
				.srcAccessMask(VK10.VK_ACCESS_HOST_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.buffer(sourceChangesHandle()).offset(0L).size(VK10.VK_WHOLE_SIZE)
			VK10.vkCmdPipelineBarrier(
				commandBuffer,
				VK10.VK_PIPELINE_STAGE_HOST_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				0,
				null, barrier, null,
			)
		}
	}

	fun accumulationHandle(width: Int, height: Int): Long {
		if (width != accumulationWidth || height != accumulationHeight) {
			if (accumulation != null) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.IDLE).use {
				context.waitForDeviceIdle()
			}
			accumulation?.destroy(device)
			accumulation = DeviceBuffer.createDeviceLocal(
				device,
				contextPhysicalDevice,
				HardwareGiverTakerGiLayout.accumulationBytes(width, height),
				VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
				false,
			)
			accumulationWidth = width
			accumulationHeight = height
		}
		return requireNotNull(accumulation).handle()
	}

	/** F3-only readback: device idle wait is deliberate; normal render never maps or waits. */
	fun debugSnapshot(): HardwareGiverTakerGiDebugSnapshot {
		if (initialized && !invalidated) {
			context.waitForDeviceIdle()
			hostCounters.read(controlDebug.mapRead())
		}
		return hostCounters.snapshot()
	}

	fun recordTakerDispatch(count: Int) = hostCounters.recordTakerDispatch(count)

	/** Reset host counters before recording GPU work, so debug never exposes stale discoveries. */
	fun invalidate() {
		hostCounters.invalidate()
		writeIndex = 0
		invalidated = true
	}

	/** Clear per-pixel RGB float bits and hit counts before every transport frame. */
	fun clearAccumulation(commandBuffer: VkCommandBuffer, width: Int, height: Int) {
		val handle = accumulationHandle(width, height)
		barrierAccumulation(commandBuffer, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
		VK10.vkCmdFillBuffer(commandBuffer, handle, 0L, HardwareGiverTakerGiLayout.accumulationBytes(width, height), 0)
		barrierAccumulation(commandBuffer, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
			VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
	}

	private fun barrierAccumulation(commandBuffer: VkCommandBuffer, srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int) {
		MemoryStack.stackPush().use { stack ->
			val barrier = VkBufferMemoryBarrier.calloc(1, stack)
			barrier[0].sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
				.srcAccessMask(srcAccess).dstAccessMask(dstAccess)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.buffer(requireNotNull(accumulation).handle()).offset(0L).size(VK10.VK_WHOLE_SIZE)
			VK10.vkCmdPipelineBarrier(commandBuffer, srcStage, dstStage, 0, null, barrier, null)
		}
	}

	/** Make storage ready for a frame, then reset per-frame debug counters. */
	fun beginFrame(commandBuffer: VkCommandBuffer) {
		if (invalidated) {
			if (initialized) {
				barrierControl(commandBuffer, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
					VK10.VK_ACCESS_TRANSFER_WRITE_BIT, 0L, controlDebug.size())
				barrierTables(
					commandBuffer,
					VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
					VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
					VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				)
			}
			tableBuffers().forEach { buffer ->
				VK10.vkCmdFillBuffer(commandBuffer, buffer.handle(), 0L, buffer.size(), 0)
			}
			// Hard invalidation drops table state, so reset persistent counters too.
			VK10.vkCmdFillBuffer(commandBuffer, controlDebug.handle(), 0L, controlDebug.size(), 0)
			barrierTables(
				commandBuffer,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
			)
			barrierControl(commandBuffer, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, 0L, controlDebug.size())
			initialized = true
			invalidated = false
		} else {
			barrierTables(
				commandBuffer,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
				VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
			)
			copy(commandBuffer, buffers[1 - writeIndex], buffers[writeIndex])
			barrierTables(
				commandBuffer,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
			)
		}
		clearPerFrameCounters(commandBuffer)
	}

	fun swap() {
		writeIndex = 1 - writeIndex
	}

	private fun copy(commandBuffer: VkCommandBuffer, source: DeviceBuffer, destination: DeviceBuffer) {
		MemoryStack.stackPush().use { stack ->
			val region = VkBufferCopy.calloc(1, stack)
			region[0].srcOffset(0L).dstOffset(0L).size(source.size())
			VK10.vkCmdCopyBuffer(commandBuffer, source.handle(), destination.handle(), region)
		}
	}

	private fun tableBuffers(): List<DeviceBuffer> = buffers.toList()

	private fun clearPerFrameCounters(commandBuffer: VkCommandBuffer) {
		barrierControl(commandBuffer, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
			VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
			VK10.VK_ACCESS_TRANSFER_WRITE_BIT, 24L,
			HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES.toLong() - 24L)
		VK10.vkCmdFillBuffer(
			commandBuffer, controlDebug.handle(), 24L,
			HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES.toLong() - 24L, 0,
		)
		barrierControl(commandBuffer, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
			VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, 24L,
			HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES.toLong() - 24L)
	}

	private fun barrierControl(
		commandBuffer: VkCommandBuffer,
		srcStage: Int,
		dstStage: Int,
		srcAccess: Int,
		dstAccess: Int,
		offset: Long,
		size: Long,
	) {
		MemoryStack.stackPush().use { stack ->
			val barrier = VkBufferMemoryBarrier.calloc(1, stack)
			barrier[0].sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
				.srcAccessMask(srcAccess).dstAccessMask(dstAccess)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.buffer(controlDebug.handle()).offset(offset).size(size)
			VK10.vkCmdPipelineBarrier(commandBuffer, srcStage, dstStage, 0, null, barrier, null)
		}
	}

	private fun barrierTables(
		commandBuffer: VkCommandBuffer,
		srcStage: Int,
		dstStage: Int,
		srcAccess: Int,
		dstAccess: Int,
	) {
		MemoryStack.stackPush().use { stack ->
			val all = tableBuffers()
			val barriers = VkBufferMemoryBarrier.calloc(all.size, stack)
			all.forEachIndexed { index, buffer ->
				barriers[index]
					.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
					.srcAccessMask(srcAccess)
					.dstAccessMask(dstAccess)
					.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.buffer(buffer.handle())
					.offset(0L)
					.size(VK10.VK_WHOLE_SIZE)
			}
			VK10.vkCmdPipelineBarrier(commandBuffer, srcStage, dstStage, 0, null, barriers, null)
		}
	}

	override fun close() {
		buffers.forEach { it.destroy(device) }
		accumulation?.destroy(device)
		accumulation = null
		controlDebug.destroy()
		sourceChangeBuffers.forEach { it.destroy(device) }
		MemoryUtil.memFree(sourceChangeUpload)
	}
}

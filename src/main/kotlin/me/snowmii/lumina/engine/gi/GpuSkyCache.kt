package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.SkylightFrame
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier

/** Upload slots share the renderer's completion ring; no CPU or GPU waits for atmosphere work. */
internal class GpuSkyCache(context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val physicalDevice = context.requireVkPhysicalDevice()
    private val cpu = CpuSkyCache()
    private val uploads = arrayOfNulls<DeviceBuffer>(HardwareRayPipeline.SETTINGS_RING)
    private val buffers = arrayOfNulls<DeviceBuffer>(HardwareRayPipeline.SETTINGS_RING)
    private val snapshots = arrayOfNulls<SkyCacheSnapshot>(HardwareRayPipeline.SETTINGS_RING)
    private val dirty = BooleanArray(HardwareRayPipeline.SETTINGS_RING) { true }

    fun prepare(command: VkCommandBuffer, slot: Int, lighting: SkylightFrame): Long {
        val snapshot = cpu.snapshot(SkyLighting.from(lighting))
        val buffer = buffers[slot] ?: DeviceBuffer.createDeviceLocal(
            device, physicalDevice, CpuSkyCache.BYTE_SIZE.toLong(),
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
        ).also { buffers[slot] = it }
        if (dirty[slot] || snapshots[slot] !== snapshot) {
            val upload = uploads[slot] ?: DeviceBuffer.createStaging(
                device, physicalDevice, CpuSkyCache.BYTE_SIZE.toLong(),
            ).also { uploads[slot] = it }
            MemoryStack.stackPush().use { stack ->
                // A zero header selects the cheap startup fallback until the first table is ready.
                val data = snapshot?.data ?: stack.calloc(CpuSkyCache.HEADER_BYTES)
                upload.write(device, data)
                val copy = VkBufferCopy.calloc(1, stack)
                copy[0].size(data.remaining().toLong())
                VK10.vkCmdCopyBuffer(command, upload.handle(), buffer.handle(), copy)
                val barrier = VkMemoryBarrier.calloc(1, stack)
                barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
                VK10.vkCmdPipelineBarrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null)
            }
            snapshots[slot] = snapshot
            dirty[slot] = false
        }
        return buffer.handle()
    }

    fun invalidate() {
        cpu.invalidate()
        dirty.fill(true)
        // Keep slot identities until prepare replaces their GPU contents, after completion.
    }

    override fun close() {
        cpu.close()
        uploads.forEach { it?.destroy(device) }
        buffers.forEach { it?.destroy(device) }
    }
}

package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.util.concurrent.ConcurrentLinkedQueue

internal class SharcCache(context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val buffer = DeviceBuffer.createDeviceLocal(
        device, context.requireVkPhysicalDevice(), BYTE_SIZE,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
    )
    private val changed = ConcurrentLinkedQueue<BlockPos>()
    private val header = MemoryUtil.memAllocInt(HEADER_UPLOAD_WORDS)
    @Volatile private var needsClear = true
    private var airScattering = 0.0
    private var waterScattering = 0.0

    fun handle(): Long = buffer.handle()

    fun markBlockChanged(pos: BlockPos) {
        if (!needsClear) changed.add(pos.immutable())
    }

    fun invalidate() {
        needsClear = true
        changed.clear()
    }

    fun prepare(command: VkCommandBuffer, airScattering: Double, waterScattering: Double) {
        if (this.airScattering != airScattering || this.waterScattering != waterScattering) {
            invalidate()
            this.airScattering = airScattering
            this.waterScattering = waterScattering
        }
        barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
        if (needsClear) {
            VK10.vkCmdFillBuffer(command, buffer.handle(), 0L, BYTE_SIZE, 0)
            needsClear = false
        }
        header.clear()
        val sections = LinkedHashSet<Long>()
        while (true) sections += SectionPos.asLong(changed.poll() ?: break)
        val count = sections.size
        for ((i, section) in sections.take(MAX_CHANGED).withIndex()) {
            header.put(1 + i * 3, SectionPos.x(section)).put(2 + i * 3, SectionPos.y(section)).put(3 + i * 3, SectionPos.z(section))
        }
        header.put(0, count)
        VK10.nvkCmdUpdateBuffer(command, buffer.handle(), 0L,
            (if (count == 0) 1 else 1 + minOf(count, MAX_CHANGED) * 3) * 4L, MemoryUtil.memAddress(header))
        barrier(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
    }

    private fun barrier(command: VkCommandBuffer, srcAccess: Int, srcStage: Int, dstAccess: Int, dstStage: Int) {
        MemoryStack.stackPush().use { stack ->
            val b = VkMemoryBarrier.calloc(1, stack)
            b[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            VK10.vkCmdPipelineBarrier(command, srcStage, dstStage, 0, b, null, null)
        }
    }

    override fun close() {
        MemoryUtil.memFree(header)
        buffer.destroy(device)
    }

    companion object {
        const val CAPACITY = 1 shl 18
        private const val HEADER_WORDS = 64
        private const val CELL_WORDS = 16
        private const val MAX_CHANGED = 15
        private const val HEADER_UPLOAD_WORDS = 1 + MAX_CHANGED * 3
        const val BYTE_SIZE = (HEADER_WORDS + CAPACITY.toLong() * CELL_WORDS) * 4
    }
}

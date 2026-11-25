package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.core.SectionPos
import org.joml.Vector3f
import org.joml.Vector3fc
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.cos

internal class SharcCache(context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val buffer = DeviceBuffer.createDeviceLocal(
        device, context.requireVkPhysicalDevice(), BYTE_SIZE,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
    )
    private val changed = ConcurrentLinkedQueue<Long>()
    private val header = MemoryUtil.memAllocInt(HEADER_UPLOAD_WORDS)
    @Volatile private var needsClear = true
    @Volatile private var changedEverywhere = false
    private val lastSunDirection = Vector3f(Float.NaN)
    private var lastSunScale = Double.NaN
    private var lastBlockLightScale = Double.NaN

    fun handle(): Long = buffer.handle()

    fun markSectionsChanged(sectionKeys: List<Long>) {
        if (!needsClear) changed.addAll(sectionKeys)
    }

    fun invalidate() {
        needsClear = true
        changedEverywhere = false
        changed.clear()
    }

    fun observeLighting(sunDirection: Vector3fc, sunScale: Double, blockLightScale: Double) {
        val sunJumped = sunDirection.dot(lastSunDirection) < SUN_JUMP_COSINE
        if (sunJumped || sunScale != lastSunScale || blockLightScale != lastBlockLightScale) changedEverywhere = true
        lastSunDirection.set(sunDirection)
        lastSunScale = sunScale
        lastBlockLightScale = blockLightScale
    }

    fun prepare(command: VkCommandBuffer): Int {
        if (needsClear) {
            beforeTransfer(command)
            VK10.vkCmdFillBuffer(command, buffer.handle(), 0L, BYTE_SIZE, 0)
            afterTransfer(command)
            needsClear = false
            changedEverywhere = false
            changed.clear()
            return 0
        }
        if (changedEverywhere) {
            changedEverywhere = false
            changed.clear()
            return MAX_CHANGED + 1
        }
        val first = changed.poll() ?: return 0
        val sections = LinkedHashSet<Long>()
        sections += first
        while (sections.size <= MAX_CHANGED) sections += changed.poll() ?: break
        if (sections.size > MAX_CHANGED) {
            changed.clear()
            return MAX_CHANGED + 1
        }
        for ((i, section) in sections.withIndex()) {
            header.put(i * 3, SectionPos.x(section)).put(i * 3 + 1, SectionPos.y(section)).put(i * 3 + 2, SectionPos.z(section))
        }
        beforeTransfer(command)
        VK10.nvkCmdUpdateBuffer(command, buffer.handle(), 4L, sections.size * 12L, MemoryUtil.memAddress(header))
        afterTransfer(command)
        return sections.size
    }

    private fun beforeTransfer(command: VkCommandBuffer) =
        barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)

    private fun afterTransfer(command: VkCommandBuffer) =
        barrier(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)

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
        const val RESOLVE_GROUP_SIZE = 64
        private const val HEADER_WORDS = 64
        private const val CELL_WORDS = 16
        private const val MAX_CHANGED = 15
        private const val HEADER_UPLOAD_WORDS = MAX_CHANGED * 3
        private const val SUN_JUMP_DEGREES = 2.0
        private val SUN_JUMP_COSINE = cos(Math.toRadians(SUN_JUMP_DEGREES)).toFloat()
        const val BYTE_SIZE = (HEADER_WORDS + CAPACITY.toLong() * CELL_WORDS) * 4
    }
}

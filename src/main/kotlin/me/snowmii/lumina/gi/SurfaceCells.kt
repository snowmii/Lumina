package me.snowmii.lumina.gi

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** GPU memory for something learned per patch of surface. What a patch remembers is up to the shader that owns it. */
class SurfaceCells(private val context: VulkanContext, private val bytes: Long) : AutoCloseable {
    private val buffer = DeviceBuffer.createDeviceLocal(
        context.vkDevice,
        bytes,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
            VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT,
        false,
    )
    private var needsClear = true
    var frame = 0; private set
    val handle: Long get() = buffer.handle()

    fun invalidate() {
        needsClear = true
    }

    fun prepare(cmd: VkCommandBuffer) {
        frame++
        if (!needsClear) return
        cmd.transferBetweenShaders(context.shaderStages) { VK10.vkCmdFillBuffer(cmd, handle, 0L, bytes, 0) }
        needsClear = false
    }

    fun emptyDirtyQueue(cmd: VkCommandBuffer) = cmd.transferBetweenShaders(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT) {
        VK10.vkCmdUpdateBuffer(cmd, handle, DIRTY_DISPATCH_OFFSET, EMPTY_DIRTY_QUEUE)
    }

    override fun close() = buffer.close()

    companion object {
        const val BUCKETS = 4096
        const val CELLS = BUCKETS * 16
        const val GROUP_SIZE = 64
        const val DIRTY_DISPATCH_OFFSET = 0L
        private const val DIRTY_DISPATCH_BYTES = 16
        private val EMPTY_DIRTY_QUEUE: ByteBuffer = ByteBuffer.allocateDirect(DIRTY_DISPATCH_BYTES)
            .order(ByteOrder.nativeOrder()).putInt(0).putInt(1).putInt(1).putInt(0).flip()
        private const val BITSET_BYTES = CELLS / 8L
        private const val LIGHT_LIST_CELL_BYTES = (8 + 4 + 4) + (16 * 4 + 8) + (16 * 12 + 8) + (32 + 24 + 3) * 4
        private const val IRRADIANCE_CELL_BYTES = 4 + (4 + 12) + 8 + 16

        fun lightLists(context: VulkanContext) =
            SurfaceCells(context, DIRTY_DISPATCH_BYTES + 3 * BITSET_BYTES + CELLS.toLong() * LIGHT_LIST_CELL_BYTES)
        fun irradiance(context: VulkanContext) = SurfaceCells(context, CELLS.toLong() * IRRADIANCE_CELL_BYTES)
    }
}

package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.fillBuffer
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

/** World-space hash grid of surface cells, shared by every path vertex; layout in `light/world_grid.glsl`. */
internal class WorldGrid(private val context: VulkanContext) : AutoCloseable {
    private val buffer = DeviceBuffer.createDeviceLocal(
        context.requireVkDevice(), BYTE_SIZE,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
    )
    private var needsClear = true

    var frame = 0
        private set

    fun handle(): Long = buffer.handle()

    fun invalidate() {
        needsClear = true
    }

    /** Clears the grid when invalidated and advances the cell-age frame counter. */
    fun prepare(command: VkCommandBuffer) {
        frame++
        if (needsClear) {
            transfer(command, "g-world-grid-clear") { command.fillBuffer(buffer.handle(), 0L, BYTE_SIZE, 0) }
            needsClear = false
        }
    }

    private inline fun transfer(command: VkCommandBuffer, zone: String, record: () -> Unit) =
        LuminaFrameProfiler.captureGpu(command, zone) { command.transferBetweenShaders(context.shaderStages, record) }

    override fun close() = buffer.close()

    companion object {
        const val BUCKETS = 4096
        const val RESOLVE_GROUP_SIZE = 64
        private const val BUCKET_SLOTS = 16
        const val CELLS = BUCKETS * BUCKET_SLOTS
        private const val KEY_BYTES = Long.SIZE_BYTES
        private const val BITSET_BYTES = (CELLS / 32) * Int.SIZE_BYTES
        private const val CELL_LIGHTS = 16
        private const val CELL_DISCOVER_LIGHTS = 8
        private const val SHARED_CELL_BYTES = KEY_BYTES + Int.SIZE_BYTES
        private const val LIST_READ_BYTES = CELL_LIGHTS * Int.SIZE_BYTES + 2 * Int.SIZE_BYTES
        private const val LIST_STATE_BYTES = CELL_LIGHTS * 3 * Int.SIZE_BYTES + 2 * Int.SIZE_BYTES
        private const val LIST_STAGE_BYTES =
            (CELL_LIGHTS * 2 + CELL_DISCOVER_LIGHTS * 3 + 3) * Int.SIZE_BYTES
        private const val IRRADIANCE_BYTES = Long.SIZE_BYTES + (3 + 1 + 3 + 4) * Int.SIZE_BYTES
        private const val CELL_NON_VISITED_BYTES =
            SHARED_CELL_BYTES + LIST_READ_BYTES + LIST_STATE_BYTES + LIST_STAGE_BYTES + IRRADIANCE_BYTES
        const val BYTE_SIZE = 3L * BITSET_BYTES + CELLS.toLong() * CELL_NON_VISITED_BYTES
    }
}

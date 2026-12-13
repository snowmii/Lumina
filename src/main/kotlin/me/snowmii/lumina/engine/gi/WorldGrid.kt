package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.longs.LongSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.fillBuffer
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.commands.updateBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

/** World-space hash grid of surface cells, shared by every path vertex; layout in `light/world_grid.glsl`. */
internal class WorldGrid(private val context: VulkanContext) : AutoCloseable {
    private val buffer = DeviceBuffer.createDeviceLocal(
        context.requireVkDevice(), BYTE_SIZE,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
    )
    private var needsClear = true
    private var editsOnGpu = false

    var frame = 0
        private set

    fun handle(): Long = buffer.handle()

    fun invalidate() {
        needsClear = true
    }

    /** Clears the grid when invalidated, else hands the resolve pass the [edits] whose cells must relearn. */
    fun prepare(command: VkCommandBuffer, edits: LongSet) {
        frame++
        if (needsClear || edits.size > EDIT_CAPACITY) {
            transfer(command, "g-world-grid-clear") { command.fillBuffer(buffer.handle(), 0L, BYTE_SIZE, 0) }
            editsOnGpu = false
        } else if (edits.isNotEmpty() || editsOnGpu) {
            transfer(command, "g-world-grid-edits") { uploadEdits(command, edits) }
            editsOnGpu = edits.isNotEmpty()
        }
        needsClear = false
        edits.clear()
    }

    private fun uploadEdits(command: VkCommandBuffer, edits: LongSet) {
        val words = MemoryUtil.memAllocInt((edits.size + 1) * EDIT_WORDS)
        try {
            words.put(edits.size).put(0).put(0).put(0)
            val iterator = edits.iterator()
            while (iterator.hasNext()) {
                val key = iterator.nextLong()
                words.put(SectionPos.x(key)).put(SectionPos.y(key)).put(SectionPos.z(key)).put(0)
            }
            command.updateBuffer(buffer.handle(), EDITS_OFFSET, words.flip())
        } finally {
            MemoryUtil.memFree(words)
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
        private const val CELL_STAGE_LIGHTS = 24
        private const val CELL_READ_BYTES = CELL_LIGHTS * Int.SIZE_BYTES
        private const val SCALAR_WORDS_PER_CELL = 6
        private const val STAGE_WORDS_PER_LIGHT = 2
        private const val HISTORY_WORDS_PER_LIGHT = 1
        private const val IRRADIANCE_READ_BYTES = Long.SIZE_BYTES
        private const val STAGE_IRRADIANCE_WORDS = 4
        private const val HISTORY_IRRADIANCE_WORDS = 3
        private const val RECENT_WORDS = 2
        private const val CELL_READ_TOTAL_BYTES = CELL_READ_BYTES + IRRADIANCE_READ_BYTES
        private const val CELL_NON_VISITED_BYTES = KEY_BYTES + CELL_READ_TOTAL_BYTES + Int.SIZE_BYTES * (
            SCALAR_WORDS_PER_CELL +
                CELL_LIGHTS * HISTORY_WORDS_PER_LIGHT +
                CELL_STAGE_LIGHTS * STAGE_WORDS_PER_LIGHT +
                STAGE_IRRADIANCE_WORDS + HISTORY_IRRADIANCE_WORDS + RECENT_WORDS
        )
        private const val EDITS_OFFSET = 2L * BITSET_BYTES + CELLS.toLong() * CELL_NON_VISITED_BYTES
        private const val EDIT_WORDS = 4
        private const val UPDATE_BUFFER_MAX_BYTES = 65536
        private const val EDIT_CAPACITY = UPDATE_BUFFER_MAX_BYTES / (EDIT_WORDS * Int.SIZE_BYTES) - 1
        const val BYTE_SIZE = EDITS_OFFSET + (EDIT_CAPACITY + 1L) * EDIT_WORDS * Int.SIZE_BYTES
    }
}

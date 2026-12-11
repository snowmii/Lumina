package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.fillBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

/** World-space hash grid of surface cells, shared by every path vertex; layout in `rewrites/world_grid.glsl`. */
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

    fun prepare(command: VkCommandBuffer) {
        frame++
        if (!needsClear) return
        LuminaFrameProfiler.captureGpu(command, "g-world-grid-clear") {
            val shaderStages = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
                if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
            command.memoryBarrier(
                shaderStages, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            )
            command.fillBuffer(buffer.handle(), 0L, BYTE_SIZE, 0)
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, shaderStages,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
        }
        needsClear = false
    }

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
        private const val SCALAR_WORDS_PER_CELL = 7
        private const val STAGE_WORDS_PER_LIGHT = 2
        private const val HISTORY_WORDS_PER_LIGHT = 1
        private const val CELL_NON_VISITED_BYTES = KEY_BYTES + CELL_READ_BYTES + Int.SIZE_BYTES * (
            SCALAR_WORDS_PER_CELL +
                CELL_LIGHTS * HISTORY_WORDS_PER_LIGHT +
                CELL_STAGE_LIGHTS * STAGE_WORDS_PER_LIGHT
        )
        const val BYTE_SIZE = 2L * BITSET_BYTES + CELLS.toLong() * CELL_NON_VISITED_BYTES
    }
}

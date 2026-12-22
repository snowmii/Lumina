package me.snowmii.lumina.gi

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.AsyncGpuReadback
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

class BounceStepTiming(private val context: VulkanContext) : AutoCloseable {
    class Totals(val nanos: LongArray, val lanes: LongArray)

    private val counters = DeviceBuffer.createDeviceLocal(
        context.vkDevice, BYTES,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        false,
    )
    private val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
    private var cleared = false
    @Volatile
    var totals: Totals? = null; private set

    fun handle(): Long = counters.handle()

    fun clearOnce(cmd: VkCommandBuffer) {
        if (cleared) return
        VK10.vkCmdFillBuffer(cmd, counters.handle(), 0L, BYTES, 0)
        cmd.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        cleared = true
    }

    fun record(cmd: VkCommandBuffer) {
        readback.pollIfComplete()?.let { bytes ->
            val nanos = LongArray(STEP_SLOTS)
            val lanes = LongArray(STEP_SLOTS)
            for (slot in 0..<WARP_SLOTS) for (step in 0..<STEP_SLOTS) {
                val off = (slot * STEP_SLOTS + step) * 16
                nanos[step] += bytes.getLong(off); lanes[step] += bytes.getLong(off + 8)
            }
            totals = Totals(nanos, lanes)
        }
        if (!readback.beginRecord(BYTES)) return
        cmd.memoryBarrier(
            KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        cmd.copyBuffer(counters.handle(), readback.handle, BYTES)
        readback.recordHostBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
    }

    fun submitted(token: CompletionToken) = readback.onSubmitted(token)
    override fun close() {
        readback.close(); context.retire(context.lastSubmittedToken(), counters::close)
    }

    companion object {
        val enabled: Boolean = java.lang.Boolean.getBoolean("lumina.profile.bounceSteps")
        private const val STEP_SLOTS = 128
        private const val WARP_SLOTS = 1024
        private const val BYTES = WARP_SLOTS.toLong() * STEP_SLOTS * 16L
        private val LAPS = listOf(
            "total", "load", "trace", "specular-distance", "sky", "context", "glass", "decode", "hit-weight", "grid",
            "prepare/visit", "prepare/choose/setup", "prepare/choose/pick", "prepare/choose/pdf",
            "prepare/choose/point", "prepare/choose/point-check", "prepare/choose/emitted", "prepare/contribution",
            "prepare/tail", "prepare/return", "scatter", "shadow/trace", "shadow/train", "shadow/return",
            "hop-end", "idle", "output",
        )
        private val PATH_ENDS = listOf(
            "sky",
            "glass-budget",
            "glass-stop",
            "no-geometry",
            "bounce-limit",
            "distance",
            "no-direction",
            "dark",
            "roulette",
            "irradiance-cache",
        )
        private val PATH_EVENTS = listOf("diffuse", "rough-specular", "mirror", "glass")
        val STEPS: Map<Int, String> = buildMap {
            LAPS.forEachIndexed { id, n -> put(id, n) }
            PATH_ENDS.forEachIndexed { id, n -> put(32 + id, "path-end/$n") }
            for (h in 0..PathTraceState.MAX_BOUNCE_HOPS) PATH_EVENTS.forEachIndexed { k, n ->
                put(
                    48 + h * 4 + k,
                    "path-hops-$h/$n",
                )
            }
        }
    }
}

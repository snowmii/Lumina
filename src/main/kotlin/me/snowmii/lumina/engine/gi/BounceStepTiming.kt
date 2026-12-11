package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.AsyncGpuReadback
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.fillBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

/**
 * GPU time spent in each step of the bounce shader, from its profile build (`-Pprofile.bounceSteps=true`).
 * Counters only grow; the latest copy that reached the CPU is in [totals].
 */
internal class BounceStepTiming(private val context: VulkanContext) : AutoCloseable {
    class Totals(val nanos: LongArray, val lanes: LongArray)

    private val counters = DeviceBuffer.createDeviceLocal(
        context.requireVkDevice(), BYTES,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
            VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        false,
    )
    private val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
    private var cleared = false

    @Volatile
    var totals: Totals? = null
        private set

    fun handle(): Long = counters.handle()

    fun clearOnce(commandBuffer: VkCommandBuffer) {
        if (cleared) return
        commandBuffer.fillBuffer(counters.handle(), 0L, BYTES, 0)
        commandBuffer.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        cleared = true
    }

    fun record(commandBuffer: VkCommandBuffer) {
        readback.pollIfComplete()?.let { bytes ->
            val nanos = LongArray(STEP_SLOTS)
            val lanes = LongArray(STEP_SLOTS)
            for (slot in 0..<WARP_SLOTS) for (step in 0..<STEP_SLOTS) {
                val offset = ((slot * STEP_SLOTS + step) * 2) * Long.SIZE_BYTES
                nanos[step] += bytes.getLong(offset)
                lanes[step] += bytes.getLong(offset + Long.SIZE_BYTES)
            }
            totals = Totals(nanos, lanes)
        }
        if (!readback.beginRecord(BYTES)) return
        commandBuffer.memoryBarrier(
            KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        commandBuffer.copyBuffer(counters.handle(), readback.handle, BYTES)
        readback.recordHostBarrier(
            commandBuffer, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
    }

    fun submitted(token: CompletionToken) = readback.onSubmitted(token)

    override fun close() {
        readback.close()
        context.retire(context.lastSubmittedToken(), counters::close)
    }

    companion object {
        val enabled: Boolean = java.lang.Boolean.getBoolean("lumina.profile.bounceSteps")

        private val LAPS = listOf(
            "total", "load", "trace", "specular-distance", "sky", "context", "glass", "decode", "hit-weight", "grid",
            "prepare/visit", "prepare/choose/setup", "prepare/choose/pick", "prepare/choose/pdf",
            "prepare/choose/point", "prepare/choose/point-check", "prepare/choose/emitted", "prepare/contribution",
            "prepare/tail", "prepare/return", "scatter", "shadow/trace", "shadow/train", "shadow/return",
            "hop-end", "idle", "output",
        )
        private val PATH_ENDS = listOf(
            "sky", "glass-budget", "glass-stop", "no-geometry", "bounce-limit", "distance", "no-direction", "dark",
            "roulette", "irradiance-cache",
        )
        private val PATH_EVENT_KINDS = listOf("diffuse", "rough-specular", "mirror", "glass")
        private const val PATH_END = 32
        private const val PATH_EVENTS = 48
        private const val PATH_MAX_HOPS = 16

        /** Slot id to name, matching the STEP_ and PATH_ ids in step_timing.glsl. */
        val STEPS: Map<Int, String> = buildMap {
            LAPS.forEachIndexed { id, name -> put(id, name) }
            PATH_ENDS.forEachIndexed { id, name -> put(PATH_END + id, "path-end/$name") }
            for (hops in 0..PATH_MAX_HOPS) PATH_EVENT_KINDS.forEachIndexed { kind, name ->
                put(PATH_EVENTS + hops * PATH_EVENT_KINDS.size + kind, "path-hops-$hops/$name")
            }
        }
        private const val STEP_SLOTS = 128
        private const val WARP_SLOTS = 1024
        private const val BYTES = WARP_SLOTS.toLong() * STEP_SLOTS * 2 * Long.SIZE_BYTES
    }
}

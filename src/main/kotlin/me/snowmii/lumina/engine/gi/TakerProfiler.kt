package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.TakerSample
import me.snowmii.lumina.TakerStage
import me.snowmii.lumina.vk.AsyncGpuReadback
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteBuffer

/** One readback in flight. Busy frames use the ordinary shader; no GPU waits or buffer reuse races. */
internal class TakerProfiler(context: VulkanContext) : AutoCloseable {
    private val readback = AsyncGpuReadback(
        context, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
    )
    private var frameId = 0L
    private var width = 0
    private var height = 0

    fun prepare(command: VkCommandBuffer, width: Int, height: Int, sequence: Int): Long? {
        if (readback.busy) {
            val bytes = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.TAKER_READBACK).use {
                readback.pollIfComplete()
            } ?: return null
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.TAKER_DECODE).use {
                LuminaFrameProfiler.recordTaker(decodeTakerSample(frameId, this.width, this.height, bytes))
            }
        }
        if (!LuminaFrameProfiler.isCapturing() || sequence % 31 != 0) return null
        val size = ((width + 31) / 32) * ((height + 31) / 32) * TAKER_PROFILE_RECORDS * 16
        if (!readback.beginRecord(size.toLong())) return null
        this.width = width
        this.height = height
        frameId = LuminaFrameProfiler.currentFrameId()
        val handle = readback.handle
        VK10.vkCmdFillBuffer(command, handle, 0, size.toLong(), 0)
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
            VK10.vkCmdPipelineBarrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null)
        }
        LuminaFrameProfiler.markTakerInstrumented(frameId)
        return handle
    }

    fun finish(command: VkCommandBuffer) = readback.recordHostBarrier(command,
        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT)

    fun submitted(token: GpuCompletionToken) = readback.onSubmitted(token)

    override fun close() = readback.close()
}

// Index = shader stage id (taker_profile.glsl). Indented rows are counted only inside their parent.
private val takerStageNames = listOf(
    "Primary G-buffer decode",
    "Nearest-material query (inclusive)",
    "  Ray traversal proceed",
    "  Candidate texture / alpha test",
    "  Committed material / filtering",
    "  Ray query initialize",
    "  Candidate geometry / acceptance",
    "  Confirm intersection",
    "Surface scattering",
    "NEE-AT evaluation (inclusive)",
    "  Candidate sampling / reservoir",
    "  Visible sample MIS / BSDF",
    "  Shadow query (inclusive)",
    "    Shadow distant connection (inclusive)",
    "    Shadow traversal proceed",
    "    Shadow alpha-test candidates",
    "    Shadow translucent-layer candidates",
    "    Shadow ray query initialize",
    "BSDF-hit emitter lookup / MIS",
    "NEE request store",
    "PROBE requests own", "PROBE requests warp max", "PROBE requests warp mean x100",
)

/** Must match TAKER_PROFILE_RECORDS in taker_profile.glsl. */
internal const val TAKER_PROFILE_RECORDS = 23 // T8PROBE

internal fun decodeTakerSample(frameId: Long, width: Int, height: Int, bytes: ByteBuffer): TakerSample {
    val stride = TAKER_PROFILE_RECORDS * 16
    require(bytes.limit() % stride == 0) { "Incomplete taker profiling tile" }
    val ticks = LongArray(TAKER_PROFILE_RECORDS)
    val calls = LongArray(TAKER_PROFILE_RECORDS)
    // Read each tile contiguously instead of scanning the buffer once per stage.
    var tile = 0
    while (tile < bytes.limit()) {
        for (stage in 0 until TAKER_PROFILE_RECORDS) {
            val offset = tile + stage * 16
            ticks[stage] += (bytes.getInt(offset).toLong() and 0xffffffffL) +
                ((bytes.getInt(offset + 4).toLong() and 0xffffffffL) shl 32)
            calls[stage] += bytes.getInt(offset + 8).toLong() and 0xffffffffL
        }
        tile += stride
    }
    val stages = takerStageNames.mapIndexed { stage, name -> TakerStage(name, ticks[stage], calls[stage]) }
    return TakerSample(frameId, width, height, stages)
}

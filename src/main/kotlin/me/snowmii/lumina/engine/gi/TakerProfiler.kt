package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.TakerSample
import me.snowmii.lumina.TakerStage
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.GpuCompletionToken
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One readback in flight. Busy frames use the ordinary shader; no GPU waits or buffer reuse races. */
internal class TakerProfiler(private val context: VulkanContext) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var readback: ByteBuffer? = null
    private var pending: GpuCompletionToken? = null
    private var frameId = 0L
    private var width = 0
    private var height = 0

    private var recording = false
    private var readbackMemoryProperties: Int? = null

    fun prepare(command: VkCommandBuffer, width: Int, height: Int, sequence: Int): Long? {
        val token = pending
        if (token != null) {
            if (context.completedToken() < token) return null
            val bytes = readback?.clear()
            val buf = buffer
            if (bytes != null && buf != null) {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.TAKER_READBACK).use {
                    buf.read(context.requireVkDevice(), bytes)
                }
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.TAKER_DECODE).use {
                    LuminaFrameProfiler.recordTaker(decodeTakerSample(frameId, this.width, this.height, bytes))
                }
            }
            pending = null
        }
        if (!LuminaFrameProfiler.isCapturing() || sequence % 31 != 0) return null
        val size = ((width + 31) / 32) * ((height + 31) / 32) * TAKER_PROFILE_RECORDS * 16
        if (buffer?.size() != size.toLong()) {
            val properties = readbackMemoryProperties ?: MemoryStack.stackPush().use { stack ->
                val memory = VkPhysicalDeviceMemoryProperties.calloc(stack)
                VK10.vkGetPhysicalDeviceMemoryProperties(context.requireVkPhysicalDevice(), memory)
                takerReadbackMemoryProperties(IntArray(memory.memoryTypeCount()) { memory.memoryTypes(it).propertyFlags() })
            }.also { readbackMemoryProperties = it }
            fun create(flags: Int) = DeviceBuffer.create(
                context.requireVkDevice(), context.requireVkPhysicalDevice(), size.toLong(),
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, flags, false,
            )
            val replacement = try {
                create(properties)
            } catch (failure: IllegalStateException) {
                // A physical memory type may not be compatible with this buffer's memoryTypeBits.
                // Fall back only for that capability failure; allocation/device failures propagate.
                if (properties and VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT == 0 ||
                    failure.message != "No suitable Vulkan memory type for properties $properties") throw failure
                val coherent = properties and VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT.inv()
                readbackMemoryProperties = coherent
                create(coherent)
            }
            val replacementBytes = prepareTakerReadback(replacement, {
                it.mapPersistently(context.requireVkDevice())
                MemoryUtil.memAlloc(size).order(ByteOrder.nativeOrder())
            }, { it.destroy(context.requireVkDevice()) })
            // Keep the completed old allocation valid until both replacement resources exist.
            val previousBuffer = buffer
            val previousBytes = readback
            buffer = replacement
            readback = replacementBytes
            previousBuffer?.destroy(context.requireVkDevice())
            previousBytes?.let(MemoryUtil::memFree)
        }
        this.width = width
        this.height = height
        frameId = LuminaFrameProfiler.currentFrameId()
        val handle = requireNotNull(buffer).handle()
        VK10.vkCmdFillBuffer(command, handle, 0, size.toLong(), 0)
        barrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
        LuminaFrameProfiler.markTakerInstrumented(frameId)
        recording = true
        return handle
    }

    fun finish(command: VkCommandBuffer) = barrier(command, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK10.VK_PIPELINE_STAGE_HOST_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_HOST_READ_BIT)

    fun submitted(token: GpuCompletionToken) {
        if (recording) {
            pending = token
            recording = false
        }
    }

    private fun barrier(command: VkCommandBuffer, srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            VK10.vkCmdPipelineBarrier(command, srcStage, dstStage, 0, barrier, null, null)
        }
    }

    override fun close() {
        val previousBuffer = buffer
        val previousBytes = readback
        buffer = null
        readback = null
        pending = null
        recording = false
        previousBuffer?.destroy(context.requireVkDevice())
        previousBytes?.let(MemoryUtil::memFree)
    }
}

/** Records per sampled tile. Query steps occupy the tail; shader stride must match. */
internal const val TAKER_PROFILE_QUERY_STEPS = 16
internal const val TAKER_PROFILE_QUERY_STEP_BASE = 19
internal const val TAKER_PROFILE_RECORDS = TAKER_PROFILE_QUERY_STEP_BASE + TAKER_PROFILE_QUERY_STEPS + 6

/** A mapping/host-allocation failure releases only the new buffer; its owner has not adopted it yet. */
internal inline fun <T, R> prepareTakerReadback(allocation: T, initialize: (T) -> R, release: (T) -> Unit): R {
    val initialized = runCatching { initialize(allocation) }
    initialized.exceptionOrNull()?.let { failure ->
        runCatching { release(allocation) }.exceptionOrNull()?.let(failure::addSuppressed)
    }
    return initialized.getOrThrow()
}

/** Prefer cached host reads; coherent visibility remains required in both paths. */
internal fun takerReadbackMemoryProperties(memoryTypes: IntArray): Int {
    val coherent = VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
    val cached = coherent or VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT
    return if (memoryTypes.any { it and cached == cached }) cached else coherent
}

private val takerStageNames = listOf("Primary G-buffer decode", "Primary setup / emission", "Primary ray generation",
        "Nearest-material query (inclusive)", "Mirror / refraction guides", "Sky miss shading",
        "Medium attenuation", "Hit emission", "Dielectric scattering", "Hit BSDF / normal decode",
        "Surface scattering", "Russian roulette", "Output guides / accumulation / stores",
        "  Ray traversal proceed", "  Candidate texture / alpha test", "  Committed material / filtering",
        "  Ray query initialize", "  Candidate geometry / acceptance", "  Confirm intersection") +
        (1..TAKER_PROFILE_QUERY_STEPS).map { "Query step $it (inclusive)" } +
        listOf("Learned light NEE, primary", "Learned light NEE, bounces",
            "  Surface proposal / texel pick", "  Surface direction PDF", "  Light first-hit visibility",
            "  Light endpoint material query")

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

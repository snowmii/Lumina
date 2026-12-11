package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.updateBuffer
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.IntBuffer

class PathTraceState(private val context: VulkanContext) : AutoCloseable {
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(context.requireVkDevice(),
        16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    internal val skyCache = GpuSkyCache(context)
    internal val worldGrid = WorldGrid(context)
    internal val bounceSteps = if (BounceStepTiming.enabled) BounceStepTiming(context) else null
    internal var skySettings: FloatArray? = null
    private var neeAtLights: NeeAtLights? = null
    internal val reference = ReferenceAccumulation(context)
    private var primaryHits: DeviceBuffer? = null
    private var primaryHitsAddress = 0L
    private var primaryHitPixels = 0L

    internal fun primaryHits(width: Int, height: Int): Long {
        val pixels = paddedPixels(width, height)
        val current = primaryHits
        if (current != null && primaryHitPixels == pixels) return current.handle()
        val bytes = Math.addExact(
            Math.multiplyExact(pixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL),
            QUEUE_ARGS_BYTES,
        )
        val device = context.requireVkDevice()
        val replacement = DeviceBuffer.createDeviceLocal(device,
            bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT or
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, deviceAddress = true)
        current?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        primaryHits = replacement
        primaryHitsAddress = replacement.deviceAddress(device)
        primaryHitPixels = pixels
        return replacement.handle()
    }

    internal fun recordQueueReset(commandBuffer: VkCommandBuffer) {
        val buffer = primaryHits ?: return
        val offset = Math.multiplyExact(primaryHitPixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL)
        MemoryStack.stackPush().use { stack ->
            recordShaderVisibleUpdate(commandBuffer, buffer, offset, stack.ints(0, 1, 1, 0, 0, 1, 1, 0))
        }
    }

    internal fun bounceTraceArgsAddress(): Long =
        primaryHitsAddress + Math.multiplyExact(primaryHitPixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL)

    internal fun reflectionTraceArgsAddress(): Long = bounceTraceArgsAddress() + TRACE_RAYS_SLOT_BYTES

    private fun recordShaderVisibleUpdate(
        commandBuffer: VkCommandBuffer, buffer: DeviceBuffer, offset: Long, words: IntBuffer,
    ) {
        val shaderStages = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
        commandBuffer.memoryBarrier(
            shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        commandBuffer.updateBuffer(buffer.handle(), offset, words)
        commandBuffer.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        )
    }

    internal companion object {
        private const val TRACE_RAYS_SLOT_BYTES = 16L
        private const val QUEUE_ARGS_BYTES = 2L * TRACE_RAYS_SLOT_BYTES

        fun fitsPrimaryHits(width: Int, height: Int, storageRange: Long): Boolean =
            paddedPixels(width, height) <= (storageRange - QUEUE_ARGS_BYTES) / PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL

        private fun paddedPixels(width: Int, height: Int): Long {
            val tilesX = (width + 7L) / 8L
            val tilesY = (height + 7L) / 8L
            return tilesX * tilesY * 64L
        }
    }

    internal fun lightsForFrame(enabled: Boolean): NeeAtLights? {
        if (enabled) return neeAtLights ?: NeeAtLights(context).also { neeAtLights = it }
        val previous = neeAtLights ?: return null
        neeAtLights = null
        context.retire(context.lastSubmittedToken(), previous::close)
        return null
    }

    fun invalidate() {
        skySettings = null
        reference.invalidate()
        worldGrid.invalidate()
        neeAtLights?.invalidate()
    }

    override fun close() {
        reference.close()
        neeAtLights?.close()
        neeAtLights = null
        skyCache.close()
        worldGrid.close()
        bounceSteps?.close()
        primaryHits?.close()
        primaryHits = null
        unusedStorage.close()
    }
}

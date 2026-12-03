package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

class PathTraceState(private val context: VulkanContext) : AutoCloseable {
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(context.requireVkDevice(),
        16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    internal val skyCache = GpuSkyCache(context)
    internal var skySettings: FloatArray? = null
    private var neeAtLights: NeeAtLights? = null
    internal val reference = ReferenceAccumulation(context)
    private var primaryHits: DeviceBuffer? = null
    private var primaryHitsAddress = 0L
    private var primaryHitPixels = 0L
    private var primaryHitsZeroed = false

    internal fun primaryHits(width: Int, height: Int): Long {
        val pixels = paddedPixels(width, height)
        val current = primaryHits
        if (current != null && primaryHitPixels == pixels) return current.handle()
        val bytes = Math.addExact(
            Math.multiplyExact(pixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL),
            PATH_HEADER_BYTES,
        )
        val device = context.requireVkDevice()
        val replacement = DeviceBuffer.createDeviceLocal(device,
            bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT or
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, deviceAddress = true)
        current?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        primaryHits = replacement
        primaryHitsAddress = replacement.deviceAddress(device)
        primaryHitPixels = pixels
        primaryHitsZeroed = false
        return replacement.handle()
    }

    internal fun primaryHitsAddress(): Long = primaryHitsAddress

    internal fun clearPrimaryHitsIfNeeded(commandBuffer: VkCommandBuffer) {
        if (primaryHitsZeroed) return
        val buffer = primaryHits ?: return
        LuminaFrameProfiler.captureGpu(commandBuffer, "g-primary-hit-clear") {
            recordPrimaryHitClear(commandBuffer, buffer)
        }
        primaryHitsZeroed = true
    }

    private fun recordPrimaryHitClear(commandBuffer: VkCommandBuffer, buffer: DeviceBuffer) {
        val shaderStages = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
        GpuBarriers.memory(
            commandBuffer, shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        MemoryStack.stackPush().use { stack ->
            val headers = stack.ints(
                0, 1, 1, 0, 1, 1, 0, 0,
                0, 1, 1, 0, 1, 1, 0, 0,
                0, 1, 1, 0, 1, 1, 0, 0,
                0, 1, 1, 0, 1, 1, 0, 0,
            )
            VK10.vkCmdUpdateBuffer(
                commandBuffer,
                buffer.handle(),
                Math.multiplyExact(primaryHitPixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL),
                headers,
            )
        }
        GpuBarriers.memory(
            commandBuffer, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        )
    }

    internal fun pathListHeaders(width: Int, height: Int): Long =
        Math.multiplyExact(paddedPixels(width, height), PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL)

    internal companion object {
        private const val PATH_HEADER_BYTES = 128L

        fun fitsPrimaryHits(width: Int, height: Int, storageRange: Long): Boolean =
            paddedPixels(width, height) <= (storageRange - PATH_HEADER_BYTES) / PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL

        private fun paddedPixels(width: Int, height: Int): Long {
            val tilesX = (width + 7L) / 8L
            val tilesY = (height + 7L) / 8L
            return tilesX * tilesY * 64L
        }
    }

    internal var sharc: SharcCache? = null
        private set

    internal fun sharcForFrame(enabled: Boolean): SharcCache? {
        if (enabled) return sharc ?: SharcCache(context).also { sharc = it }
        val previous = sharc ?: return null
        sharc = null
        context.retire(context.lastSubmittedToken(), previous::close)
        return null
    }

    internal var worldGrid: WorldGrid? = null
        private set

    internal fun worldGridForFrame(enabled: Boolean): WorldGrid? {
        if (enabled) return worldGrid ?: WorldGrid(context).also { worldGrid = it }
        val previous = worldGrid ?: return null
        worldGrid = null
        context.retire(context.lastSubmittedToken(), previous::close)
        return null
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
        primaryHitsZeroed = false
        reference.invalidate()
        neeAtLights?.invalidate()
        sharc?.invalidate()
        worldGrid?.invalidate()
    }

    override fun close() {
        reference.close()
        neeAtLights?.close()
        neeAtLights = null
        sharc?.close()
        sharc = null
        worldGrid?.close()
        worldGrid = null
        skyCache.close()
        primaryHits?.close()
        primaryHits = null
        unusedStorage.close()
    }
}

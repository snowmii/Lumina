package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.DeviceBuffer
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier

class PathTraceState(private val context: VulkanContext) : AutoCloseable {
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(context.requireVkDevice(), context.requireVkPhysicalDevice(),
        16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    internal val skyCache = GpuSkyCache(context)
    internal var skySettings: FloatArray? = null
    private var neeAtLights: NeeAtLights? = null
    internal val reference = ReferenceAccumulation(context)
    private var primaryHits: DeviceBuffer? = null
    private var primaryHitPixels = 0L
    private var primaryHitsZeroed = false

    private fun paddedPixels(width: Int, height: Int): Long {
        val tilesX = (width + 7) / 8
        val tilesY = (height + 7) / 8
        return tilesX.toLong() * tilesY * 64L
    }

    internal fun primaryHits(width: Int, height: Int): Long {
        val pixels = paddedPixels(width, height)
        val current = primaryHits
        if (current != null && primaryHitPixels == pixels) return current.handle()
        val bytes = Math.addExact(
            Math.multiplyExact(pixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL),
            PATH_HEADER_BYTES,
        )
        val replacement = DeviceBuffer.createDeviceLocal(context.requireVkDevice(), context.requireVkPhysicalDevice(),
            bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT or
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false)
        current?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(context.requireVkDevice()) } }
        primaryHits = replacement
        primaryHitPixels = pixels
        primaryHitsZeroed = false
        return replacement.handle()
    }

    internal fun clearPrimaryHitsIfNeeded(commandBuffer: VkCommandBuffer) {
        if (primaryHitsZeroed) return
        val buffer = primaryHits ?: return
        MemoryStack.stackPush().use { stack ->
            val pre = VkMemoryBarrier.calloc(1, stack)
            pre[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, pre, null, null,
            )
            VK10.vkCmdFillBuffer(commandBuffer, buffer.handle(), 0L, VK10.VK_WHOLE_SIZE, 0)
            val fillToUpdate = VkMemoryBarrier.calloc(1, stack)
            fillToUpdate[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, fillToUpdate, null, null,
            )
            val headers = stack.ints(
                0, 1, 1, 0,
                0, 1, 1, 0,
                0, 1, 1, 0,
            )
            VK10.vkCmdUpdateBuffer(
                commandBuffer,
                buffer.handle(),
                Math.multiplyExact(primaryHitPixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL),
                headers,
            )
            val post = VkMemoryBarrier.calloc(1, stack)
            post[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, post, null, null,
            )
        }
        primaryHitsZeroed = true
    }

    internal fun pathListHeaders(width: Int, height: Int): Long =
        Math.multiplyExact(paddedPixels(width, height), PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL)

    private companion object {
        const val PATH_HEADER_BYTES = 48L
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
    }

    override fun close() {
        reference.close()
        neeAtLights?.close()
        neeAtLights = null
        sharc?.close()
        sharc = null
        skyCache.close()
        primaryHits?.destroy(context.requireVkDevice())
        primaryHits = null
        unusedStorage.destroy(context.requireVkDevice())
    }
}

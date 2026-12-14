package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.engine.water.WaterWaves
import me.snowmii.lumina.frame.SkylightFrame
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.updateBuffer
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

class PathTraceState(private val context: VulkanContext) : AutoCloseable {
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(context.requireVkDevice(),
        16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    internal val skyCache = GpuSkyCache(context)
    internal val waterWaves = WaterWaves(context)
    internal val worldGrid = WorldGrid(context)
    internal val bounceSteps = if (BounceStepTiming.enabled) BounceStepTiming(context) else null
    internal var skylight: SkylightFrame? = null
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
            val zeros = stack.mallocInt(QUEUE_ARGS_SLOTS * 4)
            repeat(QUEUE_ARGS_SLOTS) {
                zeros.put(0).put(1).put(1).put(0)
            }
            zeros.flip()
            commandBuffer.transferBetweenShaders(context.shaderStages) {
                commandBuffer.updateBuffer(buffer.handle(), offset, zeros)
            }
        }
    }

    internal fun hopTraceArgsAddress(hop: Int): Long {
        require(hop in 1..MAX_BOUNCE_HOPS) { "Invalid bounce hop: $hop" }
        return primaryHitsAddress +
            Math.multiplyExact(primaryHitPixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL) +
            (hop - 1).toLong() * INDIRECT_SLOT_BYTES
    }

    internal fun shadowDispatchArgsBuffer(): Long = checkNotNull(primaryHits) { "primaryHits buffer not initialized" }.handle()

    internal fun primaryShadowArgsOffset(): Long =
        Math.multiplyExact(primaryHitPixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL) +
            BOUNCE_ARGS_SLOTS.toLong() * INDIRECT_SLOT_BYTES

    internal companion object {
        internal const val MAX_BOUNCE_HOPS = 16
        private const val BOUNCE_ARGS_SLOTS = MAX_BOUNCE_HOPS + 1
        private const val QUEUE_ARGS_SLOTS = BOUNCE_ARGS_SLOTS + 1
        private const val INDIRECT_SLOT_BYTES = 16L
        private const val QUEUE_ARGS_BYTES = QUEUE_ARGS_SLOTS.toLong() * INDIRECT_SLOT_BYTES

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
        skylight = null
        reference.invalidate()
        worldGrid.invalidate()
        neeAtLights?.invalidate()
    }

    override fun close() {
        reference.close()
        neeAtLights?.close()
        neeAtLights = null
        skyCache.close()
        waterWaves.close()
        worldGrid.close()
        bounceSteps?.close()
        primaryHits?.close()
        primaryHits = null
        unusedStorage.close()
    }
}

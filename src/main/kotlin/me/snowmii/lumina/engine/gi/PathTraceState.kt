package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.DeviceBuffer
import org.lwjgl.vulkan.VK10

class PathTraceState(private val context: VulkanContext) : AutoCloseable {
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(context.requireVkDevice(), context.requireVkPhysicalDevice(),
        16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    internal val skyCache = GpuSkyCache(context)
    internal var skySettings: List<Float>? = null
    internal val rrDisocclusion = RrDisocclusion(context)
    private var neeAtLights: NeeAtLights? = null
    internal val reference = ReferenceAccumulation(context)
    private var primaryHits: DeviceBuffer? = null
    private var primaryHitPixels = 0L

    internal fun primaryHits(width: Int, height: Int): Long {
        val pixels = width.toLong() * height
        val current = primaryHits
        if (current != null && primaryHitPixels == pixels) return current.handle()
        val replacement = DeviceBuffer.createDeviceLocal(context.requireVkDevice(), context.requireVkPhysicalDevice(),
            Math.multiplyExact(pixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
        current?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(context.requireVkDevice()) } }
        primaryHits = replacement
        primaryHitPixels = pixels
        return replacement.handle()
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
        rrDisocclusion.close()
        skyCache.close()
        primaryHits?.destroy(context.requireVkDevice())
        primaryHits = null
        unusedStorage.destroy(context.requireVkDevice())
    }
}

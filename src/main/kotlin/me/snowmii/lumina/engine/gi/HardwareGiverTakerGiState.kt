package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.DeviceBuffer
import org.lwjgl.vulkan.VK10

class HardwareGiverTakerGiState(private val context: VulkanContext) : AutoCloseable {
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(context.requireVkDevice(), context.requireVkPhysicalDevice(),
        16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    internal val skyCache = GpuSkyCache(context)
    internal var skySettings: List<Float>? = null
    internal val rrDisocclusion = RrDisocclusion(context)
    private var neeAtLights: NeeAtLights? = null
    internal val reference = ReferenceAccumulation(context)
    internal val sharc = SharcCache(context)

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
        sharc.invalidate()
    }

    override fun close() {
        reference.close()
        neeAtLights?.close()
        neeAtLights = null
        rrDisocclusion.close()
        skyCache.close()
        sharc.close()
        unusedStorage.destroy(context.requireVkDevice())
    }
}

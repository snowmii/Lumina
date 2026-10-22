package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.DeviceBuffer
import org.lwjgl.vulkan.VK10

/** Shared reconstruction scratch, cached sky and RR history rejection. */
class HardwareGiverTakerGiState(private val context: VulkanContext) : AutoCloseable {
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(context.requireVkDevice(), context.requireVkPhysicalDevice(),
        16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    internal val skyCache = GpuSkyCache(context)
    internal val rrDisocclusion = RrDisocclusion(context)
    internal val neeAtLights = NeeAtLights(context)
    internal val reference = ReferenceAccumulation(context)

    fun invalidate() {
        reference.invalidate()
        neeAtLights.invalidate()
        rrDisocclusion.invalidate()
    }

    override fun close() {
        reference.close()
        neeAtLights.close()
        rrDisocclusion.close()
        skyCache.close()
        unusedStorage.destroy(context.requireVkDevice())
    }
}

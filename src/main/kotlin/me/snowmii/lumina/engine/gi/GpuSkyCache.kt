package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VK10

/**
 * Sky radiance table written every frame by `sky_cache_build.comp`, so the sky follows the sun
 * continuously. One device-local buffer: queue-ordered compute barriers separate the previous
 * frame's readers from the next build.
 */
internal class GpuSkyCache(context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val buffer = DeviceBuffer.createDeviceLocal(
        device, context.requireVkPhysicalDevice(), BYTE_SIZE.toLong(),
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
    )

    fun handle(): Long = buffer.handle()

    override fun close() = buffer.destroy(device)

    companion object {
        const val WIDTH = 256
        const val HEIGHT = 129
        const val HEADER_BYTES = 16
        /** Sun and moon atmospheric transmittance, appended after the radiance table. */
        const val TRANSMITTANCE_ENTRIES = 2
        const val BYTE_SIZE = HEADER_BYTES + (WIDTH * HEIGHT + TRANSMITTANCE_ENTRIES) * 16
        const val GROUP_X = 16
        const val GROUP_Y = 8
    }
}

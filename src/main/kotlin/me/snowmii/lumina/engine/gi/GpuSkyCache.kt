package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VK10

internal class GpuSkyCache(context: VulkanContext) : AutoCloseable {
    private val buffer = DeviceBuffer.createDeviceLocal(
        context.requireVkDevice(), BYTE_SIZE.toLong(),
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
    )

    fun handle(): Long = buffer.handle()

    override fun close() = buffer.close()

    companion object {
        const val WIDTH = 256
        const val HEIGHT = 129
        private const val CELESTIAL_TRANSMITTANCES = 2
        private const val BYTE_SIZE = (WIDTH * HEIGHT + CELESTIAL_TRANSMITTANCES) * 16
        const val GROUP_X = 16
        const val GROUP_Y = 8
    }
}

package me.snowmii.lumina.engine.gi

import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10

/** Reconstruction scratch, full-rate checkerboard sun and reserved descriptor storage. */
internal class TakerWavefrontBuffers(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val contextPhysicalDevice = context.requireVkPhysicalDevice()
    private var takerWavefront: DeviceBuffer? = null
    private var primarySun: DeviceBuffer? = null
    private var dummy: DeviceBuffer? = null
    private val maxStorageRange = MemoryStack.stackPush().use { stack ->
        val properties = org.lwjgl.vulkan.VkPhysicalDeviceProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceProperties(contextPhysicalDevice, properties)
        Integer.toUnsignedLong(properties.limits().maxStorageBufferRange())
    }

    fun takerWavefrontHandle(frame: GiverTakerFrame): Long {
        if (!frame.useCheckerboard && !frame.halfResolutionBounces) return dummyHandle()
        val bytes = HardwareGiverTakerGiLayout.takerWavefrontBytes(frame.width, frame.height)
        if (takerWavefront?.size() != bytes) {
            checkStorageRange(bytes)
            val replacement = DeviceBuffer.createDeviceLocal(
                device, contextPhysicalDevice, bytes,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
            )
            takerWavefront?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(device) } }
            takerWavefront = replacement
        }
        return requireNotNull(takerWavefront).handle()
    }

    fun primarySunHandle(frame: GiverTakerFrame): Long {
        if (!frame.useCheckerboard) return dummyHandle()
        val bytes = HardwareGiverTakerGiLayout.takerWavefrontBytes(frame.width, frame.height)
        if (primarySun?.size() != bytes) {
            checkStorageRange(bytes)
            val replacement = DeviceBuffer.createDeviceLocal(
                device, contextPhysicalDevice, bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
            )
            primarySun?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(device) } }
            primarySun = replacement
        }
        return requireNotNull(primarySun).handle()
    }

    private fun checkStorageRange(bytes: Long) {
        require(bytes <= maxStorageRange) {
            "GI storage requires $bytes bytes, exceeding maxStorageBufferRange"
        }
    }

    fun dummyHandle(): Long = (dummy ?: DeviceBuffer.createDeviceLocal(
        device, contextPhysicalDevice, 16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
    ).also { dummy = it }).handle()

    override fun close() {
        primarySun?.destroy(device)
        primarySun = null
        takerWavefront?.destroy(device)
        takerWavefront = null
        dummy?.destroy(device)
        dummy = null
    }
}

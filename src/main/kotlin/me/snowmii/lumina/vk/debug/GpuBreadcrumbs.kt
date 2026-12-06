package me.snowmii.lumina.vk.debug

import com.mojang.renderpearl.backend.vulkan.VulkanDebug
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTDeviceFault
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDebugUtilsLabelEXT
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceFaultAddressInfoEXT
import org.lwjgl.vulkan.VkDeviceFaultCountsEXT
import org.lwjgl.vulkan.VkDeviceFaultInfoEXT
import org.slf4j.LoggerFactory

object GpuBreadcrumbs {
    private val logger = LoggerFactory.getLogger("lumina-breadcrumbs")
    internal val enabled = java.lang.Boolean.getBoolean("lumina.debug.gpuMarkers") ||
        java.lang.Boolean.getBoolean("lumina.debug.deviceFault")

    @Volatile
    private var device: VkDevice? = null

    @Volatile
    private var debug: VulkanDebug? = null

    @Volatile
    private var checkpoints: CheckpointExtension.CheckpointStorage? = null

    @JvmStatic
    fun install(vulkanDevice: VulkanDevice, storage: CheckpointExtension.CheckpointStorage) {
        if (!enabled) return
        device = vulkanDevice.vkDevice()
        debug = vulkanDevice.instance().debug()
        checkpoints = storage
    }

    fun begin(commandBuffer: VkCommandBuffer, label: String) {
        checkpoints?.recordCheckpoint(commandBuffer, CheckpointExtension.CheckpointType.BEGIN_RENDER_PASS) { label }
        val activeDebug = debug
        if (activeDebug != null && activeDebug.enabled()) {
            activeDebug.beginDebugGroup(commandBuffer) { label }
        } else if (commandBuffer.capabilitiesInstance.vkCmdBeginDebugUtilsLabelEXT != 0L) {
            MemoryStack.stackPush().use { stack ->
                val info = VkDebugUtilsLabelEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT)
                    .pLabelName(stack.UTF8(label))
                EXTDebugUtils.vkCmdBeginDebugUtilsLabelEXT(commandBuffer, info)
            }
        }
    }

    fun end(commandBuffer: VkCommandBuffer, label: String) {
        checkpoints?.recordCheckpoint(commandBuffer, CheckpointExtension.CheckpointType.END_RENDER_PASS) { label }
        val activeDebug = debug
        if (activeDebug != null && activeDebug.enabled()) {
            activeDebug.endDebugGroup(commandBuffer)
        } else if (commandBuffer.capabilitiesInstance.vkCmdEndDebugUtilsLabelEXT != 0L) {
            EXTDebugUtils.vkCmdEndDebugUtilsLabelEXT(commandBuffer)
        }
    }

    @JvmStatic
    fun report() {
        val activeDevice = device ?: return
        if (activeDevice.capabilities.vkGetDeviceFaultInfoEXT == 0L) return
        MemoryStack.stackPush().use { stack ->
            val counts = VkDeviceFaultCountsEXT.calloc(stack).`sType$Default`()
            EXTDeviceFault.vkGetDeviceFaultInfoEXT(activeDevice, counts, null)
            val addresses = VkDeviceFaultAddressInfoEXT.calloc(counts.addressInfoCount(), stack)
            val info = VkDeviceFaultInfoEXT.calloc(stack).`sType$Default`().pAddressInfos(addresses)
            counts.vendorInfoCount(0).vendorBinarySize(0L)
            val result = EXTDeviceFault.vkGetDeviceFaultInfoEXT(activeDevice, counts, info)
            logger.error("Device fault ({}): {}", result, info.descriptionString())
            for (a in addresses) logger.error(
                "  fault address type {} at 0x{} (precision {}): {}",
                a.addressType(), java.lang.Long.toHexString(a.reportedAddress()), a.addressPrecision(),
                DeviceBuffer.describeAddress(a.reportedAddress()),
            )
        }
    }
}

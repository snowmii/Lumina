package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.AMDBufferMarker
import org.lwjgl.vulkan.EXTDeviceFault
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceFaultAddressInfoEXT
import org.lwjgl.vulkan.VkDeviceFaultCountsEXT
import org.lwjgl.vulkan.VkDeviceFaultInfoEXT
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory

/**
 * Names the Lumina GPU zone a device loss happened in. Renderpearl's checkpoints only cover its
 * own render passes; Lumina's raw command buffers write zone markers here (VK_AMD_buffer_marker).
 * Slot 0: last zone that reached top of pipe. Slot 1: last zone whose work fully completed.
 */
object GpuBreadcrumbs {
    private val logger = LoggerFactory.getLogger("lumina-breadcrumbs")
    private const val HISTORY = 4096
    private val labels = arrayOfNulls<String>(HISTORY)
    private var sequence = 0
    private var buffer: DeviceBuffer? = null
    @Volatile private var mapped = 0L
    private var device: VkDevice? = null

    // ponytail: a previous device's marker buffer is dropped, not destroyed; device re-creation is rare.
    fun install(context: VulkanContext) {
        mapped = 0L
        device = context.requireVkDevice()
        val buffer = runCatching {
            DeviceBuffer.create(context.requireVkDevice(), context.requireVkPhysicalDevice(), 256L,
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
        }.getOrElse { logger.warn("GPU breadcrumbs unavailable", it); return }
        this.buffer = buffer
        mapped = buffer.mapPersistently(context.requireVkDevice())
        MemoryUtil.memSet(mapped, 0, 8)
    }

    fun begin(commandBuffer: VkCommandBuffer, label: String) =
        write(commandBuffer, label, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0L)

    fun end(commandBuffer: VkCommandBuffer, label: String) =
        write(commandBuffer, label, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 4L)

    @Synchronized
    private fun write(commandBuffer: VkCommandBuffer, label: String, stage: Int, offset: Long) {
        val target = buffer ?: return
        if (mapped == 0L || commandBuffer.capabilities.vkCmdWriteBufferMarkerAMD == 0L) return
        val id = ++sequence
        if (id <= 0) { sequence = 1; return }
        labels[id % HISTORY] = (if (offset == 0L) "begin " else "end ") + label
        AMDBufferMarker.vkCmdWriteBufferMarkerAMD(commandBuffer, stage, target.handle(), offset, id)
    }

    /** Logs the markers; call after VK_ERROR_DEVICE_LOST, when the GPU no longer writes them. */
    @JvmStatic
    @Synchronized
    fun report() {
        if (mapped == 0L) return
        val started = MemoryUtil.memGetInt(mapped)
        val finished = MemoryUtil.memGetInt(mapped + 4L)
        fun name(id: Int) = if (id <= 0 || sequence - id >= HISTORY) "?" else labels[id % HISTORY]
        val trail = if (finished in 1..<started && started - finished < 64)
            (finished + 1..started).joinToString(" -> ") { name(it) ?: "?" } else ""
        logger.error("Device lost. Last Lumina zone completed: #{} {}. Last reached top of pipe: #{} {}. " +
            "Recorded through #{}. In flight: {}", finished, name(finished), started, name(started), sequence, trail)
        reportFault()
    }

    /** VK_EXT_device_fault details, when enabled with -Dlumina.debug.deviceFault=true. */
    private fun reportFault() {
        val device = device ?: return
        if (device.capabilities.vkGetDeviceFaultInfoEXT == 0L) return
        MemoryStack.stackPush().use { stack ->
            val counts = VkDeviceFaultCountsEXT.calloc(stack).`sType$Default`()
            EXTDeviceFault.vkGetDeviceFaultInfoEXT(device, counts, null)
            val addresses = VkDeviceFaultAddressInfoEXT.calloc(counts.addressInfoCount(), stack)
            val info = VkDeviceFaultInfoEXT.calloc(stack).`sType$Default`().pAddressInfos(addresses)
            counts.vendorInfoCount(0).vendorBinarySize(0L)
            val result = EXTDeviceFault.vkGetDeviceFaultInfoEXT(device, counts, info)
            logger.error("Device fault ({}): {}", result, info.descriptionString())
            for (a in addresses) logger.error("  fault address type {} at 0x{} (precision {}): {}",
                a.addressType(), java.lang.Long.toHexString(a.reportedAddress()), a.addressPrecision(),
                DeviceBuffer.describeAddress(a.reportedAddress()))
        }
    }
}

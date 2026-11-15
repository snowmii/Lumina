package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkFormatProperties
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.slf4j.LoggerFactory

internal class RrDisocclusion(private val context: VulkanContext) : AutoCloseable {
    private var storage: Storage? = null
    private var pipeline: HardwareRayPipeline? = null
    private var allocationWarning = false
    private val limits by lazy {
        MemoryStack.stackPush().use { stack ->
            val properties = VkPhysicalDeviceProperties.calloc(stack)
            vkGetPhysicalDeviceProperties(context.requireVkPhysicalDevice(), properties)
            val format = VkFormatProperties.calloc(stack)
            vkGetPhysicalDeviceFormatProperties(context.requireVkPhysicalDevice(), VK_FORMAT_R8G8B8A8_UNORM, format)
            Limits(properties.limits().maxImageDimension2D(),
                format.optimalTilingFeatures() and VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT != 0)
        }
    }

    fun record(command: VkCommandBuffer, frame: PathTraceFrame, depth: ImageBinding, diffuse: ImageBinding,
               descriptorSlot: Int): ImageBinding? {
        require(descriptorSlot in 0 until HardwareRayPipeline.SETTINGS_RING)
        if (!limits.maskStorage || frame.width <= 0 || frame.height <= 0 ||
            frame.width > limits.dimension || frame.height > limits.dimension) {
            unavailable("RR emissive mask exceeds device limits")
            return null
        }
        if (storage?.width != frame.width || storage?.height != frame.height) {
            val replacement = try {
                allocate(frame.width, frame.height)
            } catch (failure: IllegalStateException) {
                if (!isAllocationFailure(failure)) throw failure
                unavailable("RR emissive mask allocation unavailable", failure)
                return null
            }
            storage?.let(::retire)
            storage = replacement
        }
        val target = checkNotNull(storage)
        val activePipeline = pipeline ?: HardwareRayPipeline(context,
            "assets/lumina/shaders/rr_disocclusion.spv", 5, -1, -1, emptySet(), emptySet())
            .also { pipeline = it }
        MemoryStack.stackPush().use { stack ->
            val settings = stack.calloc(HardwareRayPipeline.SETTINGS_SIZE)
            settings.putInt(0, frame.width).putInt(4, frame.height)
            activePipeline.writeSettings(settings, descriptorSlot)
        }
        activePipeline.updateFrameBindings(depth, diffuse, target.binding)
        MemoryStack.stackPush().use { stack ->
            val image = VkImageMemoryBarrier.calloc(1, stack)
            image[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(target.binding.image)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            image[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            val memory = VkMemoryBarrier.calloc(1, stack)
            memory[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
            vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, memory, null, image)
        }
        activePipeline.dispatch(command, frame.width, frame.height)
        MemoryStack.stackPush().use { stack ->
            val memory = VkMemoryBarrier.calloc(1, stack)
            memory[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
            vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, memory, null, null)
        }
        return target.binding
    }

    private fun allocate(width: Int, height: Int): Storage {
        val image = HardwareRayOutput(context, VK_FORMAT_R8G8B8A8_UNORM)
        try {
            return Storage(width, height, image, image.ensure(width, height))
        } catch (failure: Throwable) {
            try { image.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun unavailable(message: String, failure: Throwable? = null) {
        if (!allocationWarning) {
            LoggerFactory.getLogger(RrDisocclusion::class.java).warn(message, failure)
            allocationWarning = true
        }
    }

    private fun retire(old: Storage) {
        context.retire(context.lastSubmittedToken()) { old.image.close() }
    }

    override fun close() {
        val old = storage
        val oldPipeline = pipeline
        storage = null
        pipeline = null
        if (old != null) retire(old)
        if (oldPipeline != null) context.retire(context.lastSubmittedToken()) { oldPipeline.close() }
    }

    private data class Limits(val dimension: Int, val maskStorage: Boolean)
    private data class Storage(val width: Int, val height: Int, val image: HardwareRayOutput, val binding: ImageBinding)

    private companion object {
        fun isAllocationFailure(failure: IllegalStateException): Boolean {
            val message = failure.message ?: return false
            return message.startsWith("No suitable Vulkan memory type") ||
                listOf(VK_ERROR_OUT_OF_HOST_MEMORY, VK_ERROR_OUT_OF_DEVICE_MEMORY, VK_ERROR_FORMAT_NOT_SUPPORTED)
                    .any { message.endsWith("failed with VkResult $it") }
        }
    }
}

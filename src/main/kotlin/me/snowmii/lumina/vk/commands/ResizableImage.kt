package me.snowmii.lumina.vk.commands

import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

class ResizableImage(
    private val context: VulkanContext,
    private val defaultFormat: Int = VK10.VK_FORMAT_UNDEFINED,
    private val usage: Int,
    private val requiredMemory: Int = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
    private val dstStage: Int = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
    private val dstAccess: Int = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
) : AutoCloseable {
    var current: GpuImage? = null
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var format: Int = VK10.VK_FORMAT_UNDEFINED
        private set

    val binding: ImageBinding?
        get() = current?.let { ImageBinding(it.view, it.image, format) }

    fun bindingOrCreateDummy(command: VkCommandBuffer): ImageBinding =
        binding ?: run {
            ensure(command, 1, 1)
            checkNotNull(binding)
        }

    fun ensure(
        command: VkCommandBuffer,
        width: Int,
        height: Int,
        format: Int = defaultFormat,
        dstStage: Int = this.dstStage,
        dstAccess: Int = this.dstAccess,
    ): GpuImage {
        require(width > 0 && height > 0) { "ResizableImage dimensions must be positive: ${width}x$height" }
        require(format != VK10.VK_FORMAT_UNDEFINED) { "ResizableImage format must be specified" }
        val existing = current
        if (existing != null && this.width == width && this.height == height && this.format == format) {
            return existing
        }
        val created = GpuImage.create2D(
            context.vkDevice, width, height, format, usage, requiredMemory = requiredMemory,
        )
        retire()
        current = created
        this.width = width
        this.height = height
        this.format = format
        command.transitionToGeneral(dstStage, dstAccess, created.image)
        return created
    }

    fun retire() {
        val previous = release() ?: return
        context.retire(context.lastSubmittedToken()) { previous.close() }
    }

    override fun close() {
        release()?.close()
    }

    private fun release(): GpuImage? {
        val previous = current
        current = null
        width = 0
        height = 0
        format = VK10.VK_FORMAT_UNDEFINED
        return previous
    }
}

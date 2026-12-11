package me.snowmii.lumina.engine

import me.snowmii.lumina.vk.commands.copyImage
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.imageBarriers
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice

class HardwareRayOutput(
    private val context: VulkanContext,
    private val format: Int = VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()

    private var width = 0
    private var height = 0
    private var image: GpuImage? = null
    private var needsGeneralLayout = false

    fun ensure(newWidth: Int, newHeight: Int): ImageBinding {
        if (newWidth != width || newHeight != height) {
            retireImage()
            image = GpuImage.create2D(
                device, newWidth, newHeight, format,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT or
                    VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                requiredMemory = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            )
            width = newWidth
            height = newHeight
            needsGeneralLayout = true
        }
        return binding(checkNotNull(image))
    }

    fun bindingOrCreateDummy(): ImageBinding = image?.let(::binding) ?: ensure(1, 1)

    private fun binding(owned: GpuImage) = ImageBinding(owned.view, owned.image, format)

    fun transitionLayoutIfNeeded(commandBuffer: VkCommandBuffer) {
        if (!needsGeneralLayout) return
        needsGeneralLayout = false
        commandBuffer.imageBarriers(
            VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, context.shaderStages,
            listOf(
                ImageTransition(
                    checkNotNull(image).image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                ),
            ),
        )
    }

    fun copyTo(commandBuffer: VkCommandBuffer, destination: ImageBinding) {
        val source = checkNotNull(image).image
        require(format == destination.format && source != destination.image)
        val anyAccess = VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT
        commandBuffer.imageBarriers(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            listOf(
                ImageTransition(
                    source, VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
                ),
                ImageTransition(
                    destination.image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    anyAccess, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                ),
            ),
        )
        commandBuffer.copyImage(
            source, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            destination.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, width, height,
        )
        commandBuffer.imageBarriers(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            listOf(
                ImageTransition(
                    source, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                ),
                ImageTransition(
                    destination.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, anyAccess,
                ),
            ),
        )
    }

    private fun retireImage() {
        val retired = image ?: return
        image = null
        width = 0
        height = 0
        context.retire(context.lastSubmittedToken()) { retired.close() }
    }

    override fun close() {
        image?.close()
        image = null
        width = 0
        height = 0
        needsGeneralLayout = false
    }
}

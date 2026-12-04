package me.snowmii.lumina.engine

import me.snowmii.lumina.vk.commands.copyImage
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.GpuBarriers
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.device.ImageBinding
import me.snowmii.lumina.vk.device.VulkanContext
import org.lwjgl.vulkan.KHRRayTracingPipeline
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
        val dstStages = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
        GpuBarriers.images(
            commandBuffer, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, dstStages,
            listOf(
                ImageTransition(
                    checkNotNull(image).image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                ),
            ),
        )
    }

    companion object {
        fun copyAll(commandBuffer: VkCommandBuffer, copies: List<Pair<HardwareRayOutput, ImageBinding>>) {
            if (copies.isEmpty()) return
            val before = ArrayList<ImageTransition>(copies.size * 2)
            val after = ArrayList<ImageTransition>(copies.size * 2)
            val anyAccess = VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT
            for ((output, destination) in copies) {
                val source = checkNotNull(output.image).image
                require(output.format == destination.format && source != destination.image)
                before += ImageTransition(
                    source, VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
                )
                before += ImageTransition(
                    destination.image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    anyAccess, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
                after += ImageTransition(
                    source, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                )
                after += ImageTransition(
                    destination.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, anyAccess,
                )
            }
            GpuBarriers.images(
                commandBuffer, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, before,
            )
            for ((output, destination) in copies) {
                commandBuffer.copyImage(
                    checkNotNull(output.image).image, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    destination.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, output.width, output.height,
                )
            }
            GpuBarriers.images(
                commandBuffer, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, after,
            )
        }
    }

    private fun retireImage() {
        val retired = image ?: return
        image = null
        width = 0
        height = 0
        context.retire(context.lastSubmittedToken()) { retired.destroy(device) }
    }

    override fun close() {
        image?.destroy(device)
        image = null
        width = 0
        height = 0
        needsGeneralLayout = false
    }
}

package me.snowmii.lumina.engine

import me.snowmii.lumina.vk.GpuMemoryLedger
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkImageCopy
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier

class HardwareRayOutput(
    private val context: VulkanContext,
    private val format: Int = VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()

    private var width = 0
    private var height = 0
    private var image = 0L
    private var imageView = 0L
    private var memory = 0L
    private var needsGeneralLayout = false

    fun ensure(newWidth: Int, newHeight: Int): ImageBinding {
        if (newWidth != width || newHeight != height) {
            retireImage()
            width = newWidth
            height = newHeight
            createImage()
            needsGeneralLayout = true
        }
        return ImageBinding(imageView, image, format)
    }

    fun bindingOrCreateDummy(): ImageBinding =
        if (image != 0L) ImageBinding(imageView, image, format) else ensure(1, 1)

    fun transitionLayoutIfNeeded(commandBuffer: VkCommandBuffer) {
        val firstUse = needsGeneralLayout
        if (!firstUse) return
        needsGeneralLayout = false
        val dstStages = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
        recordImageBarrier(
            commandBuffer,
            image,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            0,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            dstStages,
        )
    }

    companion object {
        fun copyAll(commandBuffer: VkCommandBuffer, copies: List<Pair<HardwareRayOutput, ImageBinding>>) {
            if (copies.isEmpty()) return
            MemoryStack.stackPush().use { stack ->
                val before = VkImageMemoryBarrier.calloc(copies.size * 2, stack)
                val after = VkImageMemoryBarrier.calloc(copies.size * 2, stack)
                fun barrier(target: VkImageMemoryBarrier, image: Long, oldLayout: Int, newLayout: Int, src: Int, dst: Int) {
                    target.sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                        .image(image).oldLayout(oldLayout).newLayout(newLayout)
                        .srcAccessMask(src).dstAccessMask(dst)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    target.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1)
                }
                for ((index, copy) in copies.withIndex()) {
                    val (source, destination) = copy
                    require(source.format == destination.format && source.image != destination.image)
                    barrier(before[index * 2], source.image, VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    barrier(before[index * 2 + 1], destination.image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    barrier(after[index * 2], source.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_ACCESS_TRANSFER_READ_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT)
                    barrier(after[index * 2 + 1], destination.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                }
                VK10.vkCmdPipelineBarrier(commandBuffer, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null as VkMemoryBarrier.Buffer?, null, before)
                val region = VkImageCopy.calloc(1, stack)
                region[0].srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
                region[0].dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
                for ((source, destination) in copies) {
                    region[0].extent().set(source.width, source.height, 1)
                    VK10.vkCmdCopyImage(commandBuffer, source.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        destination.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region)
                }
                VK10.vkCmdPipelineBarrier(commandBuffer, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    0, null as VkMemoryBarrier.Buffer?, null, after)
            }
        }
    }

    private fun recordImageBarrier(
        commandBuffer: VkCommandBuffer,
        targetImage: Long,
        oldLayout: Int,
        newLayout: Int,
        srcAccess: Int,
        dstAccess: Int,
        srcStage: Int,
        dstStage: Int,
    ) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkImageMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            barrier[0].srcAccessMask(srcAccess)
            barrier[0].dstAccessMask(dstAccess)
            barrier[0].oldLayout(oldLayout)
            barrier[0].newLayout(newLayout)
            barrier[0].srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            barrier[0].dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            barrier[0].image(targetImage)
            barrier[0].subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                srcStage,
                dstStage,
                0,
                null as VkMemoryBarrier.Buffer?,
                null,
                barrier,
            )
        }
    }

    private fun createImage() = MemoryStack.stackPush().use { stack ->
        val vma = VulkanMemory.allocatorOf(device)
        val imageInfo = VkImageCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            .imageType(VK10.VK_IMAGE_TYPE_2D)
            .format(format)
            .mipLevels(1)
            .arrayLayers(1)
            .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
            .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
            .usage(
                VK10.VK_IMAGE_USAGE_STORAGE_BIT
                    or VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                    or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            )
            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
        imageInfo.extent().set(width, height, 1)
        val placement = VmaAllocationCreateInfo.calloc(stack)
            .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
            .requiredFlags(VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
        val handle = stack.mallocLong(1)
        val allocation = stack.mallocPointer(1)
        val info = VmaAllocationInfo.calloc(stack)
        VulkanMemory.checkVk(Vma.vmaCreateImage(vma, imageInfo, placement, handle, allocation, info), "vmaCreateImage")
        image = handle[0]
        memory = allocation[0]
        GpuMemoryLedger.record(vma, memory, info.size(), info.memoryType())

        val viewInfo = VkImageViewCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
            .image(image)
            .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
            .format(format)
        viewInfo.subresourceRange()
            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
            .baseMipLevel(0)
            .levelCount(1)
            .baseArrayLayer(0)
            .layerCount(1)
        VulkanMemory.checkVk(VK10.vkCreateImageView(device, viewInfo, null, handle), "vkCreateImageView")
        imageView = handle[0]
    }

    private fun retireImage() {
        val retiredView = imageView
        val retiredImage = image
        val retiredMemory = memory
        imageView = 0L
        image = 0L
        memory = 0L
        width = 0
        height = 0
        if (retiredImage != 0L) context.retire(context.lastSubmittedToken()) {
            destroyImage(retiredView, retiredImage, retiredMemory)
        }
    }

    private fun destroyImage(view: Long, target: Long, allocation: Long) {
        if (view != 0L) VK10.vkDestroyImageView(device, view, null)
        if (allocation != 0L) GpuMemoryLedger.release(allocation)
        if (target != 0L || allocation != 0L) Vma.vmaDestroyImage(VulkanMemory.allocatorOf(device), target, allocation)
    }

    override fun close() {
        destroyImage(imageView, image, memory)
        imageView = 0L
        image = 0L
        memory = 0L
        width = 0
        height = 0
        needsGeneralLayout = false
    }

}

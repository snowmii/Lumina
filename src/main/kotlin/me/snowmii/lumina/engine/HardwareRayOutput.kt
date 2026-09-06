package me.snowmii.lumina.engine

import me.snowmii.vklib.api.ImageBinding
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkImageCopy
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice

/** RGBA16F storage target for hardware ray passes, copied into a RenderPearl target each frame. */
class HardwareRayOutput(
    private val context: VulkanContext,
) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()
    private val physicalDevice: VkPhysicalDevice = context.requireVkPhysicalDevice()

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
        return ImageBinding(imageView, image, FORMAT)
    }

    fun transitionLayoutIfNeeded(commandBuffer: VkCommandBuffer) {
        val firstUse = needsGeneralLayout
        if (!firstUse) return
        needsGeneralLayout = false
        recordImageBarrier(
            commandBuffer,
            image,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            0,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        )
    }

    fun barrierComputeToTransfer(commandBuffer: VkCommandBuffer) {
        recordImageBarrier(
            commandBuffer,
            image,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        )
    }

    fun copyTo(commandBuffer: VkCommandBuffer, destination: ImageBinding) {
        MemoryStack.stackPush().use { stack ->
            val preBarrier = VkImageMemoryBarrier.calloc(1, stack)
            preBarrier[0].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            preBarrier[0].srcAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT)
            preBarrier[0].dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            preBarrier[0].oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
            preBarrier[0].newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
            preBarrier[0].srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            preBarrier[0].dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            preBarrier[0].image(destination.image)
            preBarrier[0].subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1)

            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0,
                null as VkMemoryBarrier.Buffer?,
                null,
                preBarrier,
            )

            val region = VkImageCopy.calloc(1, stack)
            region[0]
                .srcSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region[0]
                .dstSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region[0].extent().set(width, height, 1)
            VK10.vkCmdCopyImage(
                commandBuffer,
                image,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                destination.image,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                region,
            )

            val postBarriers = VkImageMemoryBarrier.calloc(2, stack)
            postBarriers[0].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            postBarriers[0].srcAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
            postBarriers[0].dstAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
            postBarriers[0].oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
            postBarriers[0].newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            postBarriers[0].srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            postBarriers[0].dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            postBarriers[0].image(image)
            postBarriers[0].subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1)

            postBarriers[1].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            postBarriers[1].srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            postBarriers[1].dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT)
            postBarriers[1].oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
            // RenderPearl and mc-dlss both treat external engine textures as GENERAL.
            postBarriers[1].newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            postBarriers[1].srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            postBarriers[1].dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            postBarriers[1].image(destination.image)
            postBarriers[1].subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1)

            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                0,
                null as VkMemoryBarrier.Buffer?,
                null,
                postBarriers,
            )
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

    private fun createImage() {
        val imageInfo = VkImageCreateInfo.calloc()
        val imageHandle = MemoryUtil.memAllocLong(1)
        try {
            imageInfo.sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            imageInfo.imageType(VK10.VK_IMAGE_TYPE_2D)
            imageInfo.format(FORMAT)
            imageInfo.extent().set(width, height, 1)
            imageInfo.mipLevels(1)
            imageInfo.arrayLayers(1)
            imageInfo.samples(VK10.VK_SAMPLE_COUNT_1_BIT)
            imageInfo.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
            imageInfo.usage(VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
            imageInfo.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            imageInfo.initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
            VulkanMemory.checkVk(VK10.vkCreateImage(device, imageInfo, null, imageHandle), "vkCreateImage")
            image = imageHandle.get(0)
        } finally {
            imageInfo.free()
            MemoryUtil.memFree(imageHandle)
        }

        val requirements = VkMemoryRequirements.calloc()
        try {
            VK10.vkGetImageMemoryRequirements(device, image, requirements)
            val memoryHandle = MemoryUtil.memAllocLong(1)
            try {
                val allocateInfo = VkMemoryAllocateInfo.calloc()
                try {
                    allocateInfo.sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    allocateInfo.allocationSize(requirements.size())
                    allocateInfo.memoryTypeIndex(
                        VulkanMemory.findMemoryType(
                            physicalDevice,
                            requirements.memoryTypeBits(),
                            VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                        )
                    )
                    VulkanMemory.checkVk(VK10.vkAllocateMemory(device, allocateInfo, null, memoryHandle), "vkAllocateMemory")
                    memory = memoryHandle.get(0)
                } finally {
                    allocateInfo.free()
                }
                VulkanMemory.checkVk(VK10.vkBindImageMemory(device, image, memory, 0), "vkBindImageMemory")
            } finally {
                MemoryUtil.memFree(memoryHandle)
            }
        } finally {
            requirements.free()
        }

        val viewInfo = VkImageViewCreateInfo.calloc()
        val viewHandle = MemoryUtil.memAllocLong(1)
        try {
            viewInfo.sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
            viewInfo.image(image)
            viewInfo.viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
            viewInfo.format(FORMAT)
            viewInfo.subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1)
            VulkanMemory.checkVk(VK10.vkCreateImageView(device, viewInfo, null, viewHandle), "vkCreateImageView")
            imageView = viewHandle.get(0)
        } finally {
            viewInfo.free()
            MemoryUtil.memFree(viewHandle)
        }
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
        if (target != 0L) VK10.vkDestroyImage(device, target, null)
        if (allocation != 0L) VK10.vkFreeMemory(device, allocation, null)
    }

    override fun close() {
        destroyImage(imageView, image, memory)
        imageView = 0L
        image = 0L
        memory = 0L
    }

    companion object {
        private const val FORMAT = VK10.VK_FORMAT_R16G16B16A16_SFLOAT
    }
}

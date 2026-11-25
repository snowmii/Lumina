package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import java.nio.ByteOrder
import kotlin.test.assertEquals

internal class RasterInputs(private val context: VulkanContext, private val cleanup: ArrayDeque<() -> Unit>) {
    private val device = context.requireVkDevice()
    val depth = image()
    val diffuse = image()
    private val staging = DeviceBuffer.create(device, context.requireVkPhysicalDevice(),
        SIZE.toLong() * SIZE * TEXEL_BYTES, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
        .also { buffer -> cleanup.addFirst { buffer.destroy(device) } }
    private val host = MemoryUtil.memAlloc(SIZE * SIZE * TEXEL_BYTES).order(ByteOrder.nativeOrder())
        .also { buffer -> cleanup.addFirst { MemoryUtil.memFree(buffer) } }

    fun diffuseArrayView(): ImageBinding = MemoryStack.stackPush().use { stack ->
        val handle = stack.mallocLong(1)
        val info = VkImageViewCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
            .image(diffuse.image).viewType(VK_IMAGE_VIEW_TYPE_2D_ARRAY).format(diffuse.format)
        info.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
        assertEquals(VK_SUCCESS, vkCreateImageView(device, info, null, handle))
        val view = handle[0]
        cleanup.addFirst { vkDestroyImageView(device, view, null) }
        ImageBinding(view, diffuse.image, diffuse.format)
    }

    fun initialize() {
        upload(depth, floatArrayOf(0.5f, 0f, 0f, 0f))
        upload(diffuse, floatArrayOf(1f, 1f, 1f, 1f))
    }

    private fun image(): ImageBinding = MemoryStack.stackPush().use { stack ->
        val handle = stack.mallocLong(1)
        val info = VkImageCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            .imageType(VK_IMAGE_TYPE_2D).format(FORMAT).mipLevels(1).arrayLayers(1)
            .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
            .usage(VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_STORAGE_BIT)
        info.extent().set(SIZE, SIZE, 1)
        assertEquals(VK_SUCCESS, vkCreateImage(device, info, null, handle))
        val image = handle[0]
        val requirements = VkMemoryRequirements.calloc(stack)
        vkGetImageMemoryRequirements(device, image, requirements)
        val allocation = VkMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO).allocationSize(requirements.size())
            .memoryTypeIndex(VulkanMemory.findMemoryType(context.requireVkPhysicalDevice(),
                requirements.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
        assertEquals(VK_SUCCESS, vkAllocateMemory(device, allocation, null, handle))
        val memory = handle[0]
        cleanup.addFirst { vkDestroyImage(device, image, null); vkFreeMemory(device, memory, null) }
        assertEquals(VK_SUCCESS, vkBindImageMemory(device, image, memory, 0))
        val viewInfo = VkImageViewCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO).image(image).viewType(VK_IMAGE_VIEW_TYPE_2D)
            .format(FORMAT)
        viewInfo.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
        assertEquals(VK_SUCCESS, vkCreateImageView(device, viewInfo, null, handle))
        val view = handle[0]
        cleanup.addFirst { vkDestroyImageView(device, view, null) }
        ImageBinding(view, image, FORMAT)
    }

    private fun upload(image: ImageBinding, texel: FloatArray) {
        host.clear()
        repeat(SIZE * SIZE) { texel.forEach(host::putFloat) }
        host.flip()
        staging.write(device, host)
        MemoryStack.stackPush().use { stack ->
            val command = context.allocateRecordingCommandBuffer()
            val barrier = VkImageMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image.image)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
            barrier[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, barrier)
            val copy = VkBufferImageCopy.calloc(1, stack)
            copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
            copy[0].imageExtent().set(SIZE, SIZE, 1)
            vkCmdCopyBufferToImage(command, staging.handle(), image.image, VK_IMAGE_LAYOUT_GENERAL, copy)
            barrier[0].oldLayout(VK_IMAGE_LAYOUT_GENERAL).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT)
            vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier)
            context.enqueueOnEngineEncoder(command)
        }
    }

    private companion object {
        const val SIZE = 64
        const val TEXEL_BYTES = 16
        const val FORMAT = VK_FORMAT_R32G32B32A32_SFLOAT
    }
}

package me.snowmii.lumina.engine.material

import me.snowmii.lumina.engine.material.atlas.PbrAtlasCopy
import me.snowmii.lumina.engine.material.atlas.copyPbrAtlasFrames

import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.Vma
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM
import org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT
import org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL
import org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED
import org.lwjgl.vulkan.VK10.VK_IMAGE_TILING_OPTIMAL
import org.lwjgl.vulkan.VK10.VK_IMAGE_TYPE_2D
import org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
import org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
import org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED
import org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkCmdClearColorImage
import org.lwjgl.vulkan.VK10.vkCmdCopyImageToBuffer
import org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier
import kotlin.test.Test
import kotlin.test.assertEquals

class PbrAtlasVulkanTest {
    @Test
    fun changedFramesPreserveEveryMipAndNeighborAcrossArrayLayers() {
        withTestGpu { shared ->
            MemoryStack.stackPush().use { stack ->
                val cmd = shared.context.allocateRecordingCommandBuffer()
                val gpu = AtlasImages(stack, shared.cleanup, shared.device, cmd)
                val cleanup = shared.cleanup
                fun clear(image: Long, mips: Int, value: Float) = gpu.clear(image, mips, value)
                val destination = gpu.image(32, 16, 3, 3)
                gpu.clear(destination, 3, 0f, 3)
                val copies = listOf(3, 1, 2).mapIndexed { layer, mips ->
                    val source = gpu.image(8, 8, mips)
                    clear(source, mips, 1f)
                    PbrAtlasCopy(source, destination, 8, 4, 8, 8, mips, layer)
                }
                copyPbrAtlasFrames(cmd, copies)
                val allMips = copies.map { it.copy(mipLevels = 3) }
                val readbackSize = allMips.sumOf { copy ->
                    (0..<copy.mipLevels).sumOf { level -> (32 shr level) * (16 shr level) * 4L }
                }
                val readback = DeviceBuffer.createHostVisible(gpu.device, readbackSize, VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                cleanup.addFirst { readback.close() }
                gpu.recordReadback(allMips, readback)
                copies.forEach { clear(it.source, it.mipLevels, 0.25f * (it.layer + 1)) }
                copyPbrAtlasFrames(cmd, copies)
                gpu.recordReadback(allMips, readback)
                clear(copies[1].source, copies[1].mipLevels, 0.875f)
                copyPbrAtlasFrames(cmd, listOf(copies[1]))
                gpu.recordReadback(allMips, readback)
                val hostBarrier = VkMemoryBarrier.calloc(1, stack)
                hostBarrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    0, hostBarrier, null, null)
                shared.context.enqueueOnEngineEncoder(cmd)
                val result = MemoryUtil.memAlloc(readbackSize.toInt())
                try {
                    readback.read(result)
                    assertAtlasPixels(result, copies)
                } finally {
                    MemoryUtil.memFree(result)
                }
            }
        }
    }

    private fun assertAtlasPixels(result: java.nio.ByteBuffer, copies: List<PbrAtlasCopy>) {
        var byteOffset = 0
        for (copy in copies) for (level in 0..<3) {
            assertMipPixels(result, byteOffset, copy, level)
            byteOffset += (32 shr level) * (16 shr level) * 4
        }
    }

    private fun assertMipPixels(result: java.nio.ByteBuffer, byteOffset: Int, copy: PbrAtlasCopy, level: Int) {
        val width = 32 shr level
        val height = 16 shr level
        val x0 = copy.x shr level
        val y0 = copy.y shr level
        for (y in 0..<height) for (x in 0..<width) {
            val expected = if (level < copy.mipLevels && x in x0..<x0 + (8 shr level) &&
                y in y0..<y0 + (8 shr level)) listOf(64, 223, 191)[copy.layer] else 0
            for (channel in 0..<4) assertEquals(expected,
                result.get(byteOffset + (y * width + x) * 4 + channel).toInt() and 255,
                "layer=${copy.layer} mip=$level texel=($x,$y) channel=$channel")
        }
    }

    private class AtlasImages(
        val stack: MemoryStack,
        val cleanup: ArrayDeque<() -> Unit>,
        val device: VkDevice,
        val cmd: VkCommandBuffer,
    ) {
        private val handle = stack.mallocLong(1)

        fun recordReadback(copies: List<PbrAtlasCopy>, readback: DeviceBuffer) {
            val regions = VkBufferImageCopy.calloc(3, stack)
            var offset = 0L
            for (copy in copies) {
                regions.limit(copy.mipLevels)
                for (level in 0..<copy.mipLevels) {
                    regions[level].bufferOffset(offset)
                    regions[level].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(level).baseArrayLayer(copy.layer).layerCount(1)
                    regions[level].imageExtent().set(32 shr level, 16 shr level, 1)
                    offset += (32 shr level) * (16 shr level) * 4L
                }
                vkCmdCopyImageToBuffer(cmd, copy.destination, VK_IMAGE_LAYOUT_GENERAL, readback.handle(), regions)
            }
        }

        fun image(width: Int, height: Int, mips: Int, layers: Int = 1): Long {
            val info = VkImageCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM).mipLevels(mips)
                .arrayLayers(layers).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT)
            info.extent().set(width, height, 1)
            val vma = VulkanMemory.allocatorOf(device)
            val allocation = stack.mallocPointer(1)
            val placement = VmaAllocationCreateInfo.calloc(stack).requiredFlags(VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
            assertEquals(VK_SUCCESS, Vma.vmaCreateImage(vma, info, placement, handle, allocation, null))
            val image = handle[0]
            val memory = allocation[0]
            cleanup.addFirst { Vma.vmaDestroyImage(vma, image, memory) }
            val barrier = VkImageMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
            barrier[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(mips).layerCount(layers)
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, barrier)
            return image
        }

        fun clear(image: Long, mips: Int, value: Float, layers: Int = 1) {
            val range = VkImageSubresourceRange.calloc(1, stack)
            range[0].aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(mips).layerCount(layers)
            val color = VkClearColorValue.calloc(stack)
            for (channel in 0..<4) color.float32(channel, value)
            vkCmdClearColorImage(cmd, image, VK_IMAGE_LAYOUT_GENERAL, color, range)
        }
    }
}

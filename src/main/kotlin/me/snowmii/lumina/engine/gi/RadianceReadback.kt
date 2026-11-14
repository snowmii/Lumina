package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.AsyncGpuReadback
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier

internal class RadianceReadback(context: VulkanContext) : AutoCloseable {
    class Frame(val rgb: FloatArray, val nonFinite: IntArray, val invalidColor: java.util.BitSet)

    private val buffer = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
    private var width = 0
    private var height = 0
    private var images = 0
    private var recordedImages = 0

    fun discardCompleted() = buffer.discardCompleted()

    fun poll(): Frame? {
        val shorts = (buffer.pollIfComplete() ?: return null).asShortBuffer()
        val pixels = width * height
        val rgb = FloatArray(pixels * 3)
        val nonFinite = IntArray(recordedImages)
        val invalidColor = java.util.BitSet(pixels)
        for (image in 0..<recordedImages) {
            val base = image * pixels * 4
            for (pixel in 0..<pixels) for (c in 0..3) {
                val value = java.lang.Float.float16ToFloat(shorts[base + pixel * 4 + c])
                if (!value.isFinite()) {
                    nonFinite[image]++
                    if (image == 0) invalidColor.set(pixel)
                    break
                }
                if (image == 0 && c < 3) rgb[pixel * 3 + c] = value
            }
        }
        return Frame(rgb, nonFinite, invalidColor)
    }

    fun size() = width to height

    fun record(command: VkCommandBuffer, sources: List<ImageBinding>, newWidth: Int, newHeight: Int) {
        val newImages = maxOf(sources.size, images)
        if (!buffer.beginRecord(newWidth.toLong() * newHeight * 8 * newImages)) return
        width = newWidth
        height = newHeight
        images = newImages
        MemoryStack.stackPush().use { stack ->
            fun barrier(src: Int, srcStage: Int, dst: Int, dstStage: Int) {
                val b = VkMemoryBarrier.calloc(1, stack)
                b[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(src).dstAccessMask(dst)
                VK10.vkCmdPipelineBarrier(command, srcStage, dstStage, 0, b, null, null)
            }
            barrier(VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
            val region = VkBufferImageCopy.calloc(1, stack)
            region[0].imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
            region[0].imageExtent().set(width, height, 1)
            for ((index, source) in sources.withIndex()) {
                region[0].bufferOffset(index.toLong() * width * height * 8)
                VK10.vkCmdCopyImageToBuffer(command, source.image, VK10.VK_IMAGE_LAYOUT_GENERAL, buffer.handle, region)
            }
        }
        recordedImages = sources.size
        buffer.recordHostBarrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
    }

    fun submitted(token: GpuCompletionToken) = buffer.onSubmitted(token)

    override fun close() = buffer.close()
}

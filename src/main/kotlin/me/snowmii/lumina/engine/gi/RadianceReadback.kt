package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteOrder

/**
 * Copies RGBA16F images to the host for the reference tool: image 0 is the resolved radiance (the RR input),
 * the rest are RR guides checked for invalid values. One readback in flight.
 */
internal class RadianceReadback(private val context: VulkanContext) : AutoCloseable {
    /** [rgb]: image 0 as linear RGB, row 0 at the top; [nonFinite]: NaN/Inf pixel count per image. */
    class Frame(val rgb: FloatArray, val nonFinite: IntArray, val invalidColor: java.util.BitSet)

    private var buffer: DeviceBuffer? = null
    private var width = 0
    private var height = 0
    private var images = 0
    private var recordedImages = 0
    private var pending: GpuCompletionToken? = null
    private var recording = false

    /** Phase changes discard old images after completion, without allocating or decoding them. */
    fun discardCompleted() {
        pending?.let { if (context.isComplete(it)) pending = null }
    }

    fun poll(): Frame? {
        val token = pending ?: return null
        if (!context.isComplete(token)) return null
        pending = null
        val source = buffer ?: return null
        val pixels = width * height
        val bytes = MemoryUtil.memAlloc(pixels * 8 * recordedImages).order(ByteOrder.nativeOrder())
        try {
            source.read(context.requireVkDevice(), bytes)
            val shorts = bytes.asShortBuffer()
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
        } finally {
            MemoryUtil.memFree(bytes)
        }
    }

    fun size() = width to height

    fun record(command: VkCommandBuffer, sources: List<ImageBinding>, newWidth: Int, newHeight: Int) {
        recording = false
        if (pending != null) return
        val device = context.requireVkDevice()
        if (buffer == null || newWidth != width || newHeight != height || sources.size > images) {
            buffer?.destroy(device)
            width = newWidth
            height = newHeight
            images = maxOf(sources.size, images)
            buffer = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), width.toLong() * height * 8 * images,
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
        }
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
                VK10.vkCmdCopyImageToBuffer(command, source.image, VK10.VK_IMAGE_LAYOUT_GENERAL, buffer!!.handle(), region)
            }
            barrier(VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_HOST_READ_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT)
        }
        recordedImages = sources.size
        recording = true
    }

    fun submitted(token: GpuCompletionToken) {
        if (recording) {
            pending = token
            recording = false
        }
    }

    /** The GI owner waits for device idle before closing its resources. */
    override fun close() {
        buffer?.destroy(context.requireVkDevice())
        buffer = null
    }
}

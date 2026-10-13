package me.snowmii.lumina.engine.gi

import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.GpuCompletionToken
import me.snowmii.vklib.api.ImageBinding
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteOrder

/** Copies the resolved RGBA16F radiance (RR input) to the host for the reference tool. One readback in flight. */
internal class RadianceReadback(private val context: VulkanContext) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var width = 0
    private var height = 0
    private var pending: GpuCompletionToken? = null
    private var recording = false

    /** Linear RGB, row 0 at the top; null while nothing new is complete. */
    fun poll(): FloatArray? {
        val token = pending ?: return null
        if (!context.isComplete(token)) return null
        pending = null
        val source = buffer ?: return null
        val bytes = MemoryUtil.memAlloc(width * height * 8).order(ByteOrder.nativeOrder())
        try {
            source.read(context.requireVkDevice(), bytes)
            val rgb = FloatArray(width * height * 3)
            val shorts = bytes.asShortBuffer()
            for (pixel in 0..<width * height) for (c in 0..2) rgb[pixel * 3 + c] = java.lang.Float.float16ToFloat(shorts[pixel * 4 + c])
            return rgb
        } finally {
            MemoryUtil.memFree(bytes)
        }
    }

    fun size() = width to height

    fun record(command: VkCommandBuffer, image: ImageBinding, newWidth: Int, newHeight: Int) {
        recording = false
        if (pending != null) return
        val device = context.requireVkDevice()
        if (buffer == null || newWidth != width || newHeight != height) {
            buffer?.destroy(device)
            width = newWidth
            height = newHeight
            buffer = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), width.toLong() * height * 8,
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
            VK10.vkCmdCopyImageToBuffer(command, image.image, VK10.VK_IMAGE_LAYOUT_GENERAL, buffer!!.handle(), region)
            barrier(VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_HOST_READ_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT)
            // Later passes read the radiance again; the copy only read it.
        }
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

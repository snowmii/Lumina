package me.snowmii.lumina.materials

import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceRange
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class PbrAtlasVulkanTest {
    @Test
    fun bufferStripFramesPreserveEveryMipAndNeighborAcrossArrayLayers() {
        withTestGpu { shared ->
            val cmd = shared.context.allocateRecordingCommandBuffer()
            val destination = GpuImage.create2D(
                shared.device, 32, 16, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                mipLevels = 3, layers = 2,
            )
            shared.cleanup.addFirst { destination.close() }
            transitionAndClear(cmd, destination.image, 3, 2, 0f)

            val stripBytes = (8 * 8 + 4 * 4 + 2 * 2) * 4L * 2L
            val strip = DeviceBuffer.createStaging(shared.device, stripBytes)
            shared.cleanup.addFirst { strip.close() }
            val mapped = strip.mapped().order(ByteOrder.LITTLE_ENDIAN)
            val l0Val = 64.toByte()
            val l1Val = 191.toByte()
            for (i in 0 until (8 * 8 + 4 * 4 + 2 * 2) * 4) mapped.put(l0Val)
            for (i in 0 until (8 * 8 + 4 * 4 + 2 * 2) * 4) mapped.put(l1Val)

            val layerOffset = (8 * 8 + 4 * 4 + 2 * 2) * 4L
            val copies = listOf(
                PbrAtlasBufferCopy(0L, destination.image, 8, 4, 8, 8, 3, 0, 4),
                PbrAtlasBufferCopy(layerOffset, destination.image, 8, 4, 8, 8, 3, 1, 4),
            )
            copyPbrAtlasBufferFrames(cmd, strip.handle(), copies)

            val perLayerReadback = (0..<3).sumOf { level -> (32 shr level) * (16 shr level) * 4L }
            val readbackSize = perLayerReadback * 2L
            val readback = DeviceBuffer.createHostVisible(shared.device, readbackSize, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
            shared.cleanup.addFirst { readback.close() }
            recordReadback(cmd, destination.image, 32, 16, 3, 2, 4, readback.handle())
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_HOST_READ_BIT,
            )
            shared.context.enqueueOnEngineEncoder(cmd)
            val result = ByteBuffer.allocateDirect(readbackSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            readback.read(result)
            var byteOffset = 0
            for (layer in 0..<2) {
                val expectedVal = if (layer == 0) 64 else 191
                for (level in 0..<3) {
                    val w = 32 shr level
                    val h = 16 shr level
                    val x0 = 8 shr level
                    val y0 = 4 shr level
                    for (y in 0..<h) for (x in 0..<w) {
                        val expected = if (x in x0..<x0 + (8 shr level) && y in y0..<y0 + (8 shr level)) expectedVal else 0
                        for (c in 0..<4) {
                            assertEquals(expected, result.get(byteOffset + (y * w + x) * 4 + c).toInt() and 255)
                        }
                    }
                    byteOffset += w * h * 4
                }
            }
        }
    }

    @Test
    fun emissionMipPyramidUploadsR16FAndTicksFromSingleStripBuffer() {
        withTestGpu { shared ->
            val cmd = shared.context.allocateRecordingCommandBuffer()
            val mips = emissionMipLevels(4, 4)
            val pyramid = GpuImage.create2D(
                shared.device, 4, 4, VK10.VK_FORMAT_R16_SFLOAT,
                VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                mipLevels = mips, layers = 1,
            )
            shared.cleanup.addFirst { pyramid.close() }
            transitionAndClear(cmd, pyramid.image, mips, 1, 0f)

            val frame0 = bakeEmissionPyramidMips(
                ShortArray(16) { java.lang.Float.floatToFloat16(if (it < 4) 4f else 0f) }, 4, 4, mips,
            )
            val frame1 = bakeEmissionPyramidMips(
                ShortArray(16) { java.lang.Float.floatToFloat16(2f) }, 4, 4, mips,
            )
            val frameBytes = frame0.sumOf { it.size * 2L }
            val strip = DeviceBuffer.createStaging(shared.device, frameBytes * 2L)
            shared.cleanup.addFirst { strip.close() }
            val mapped = strip.mapped().order(ByteOrder.LITTLE_ENDIAN)
            for (level in frame0) for (s in level) mapped.putShort(s)
            for (level in frame1) for (s in level) mapped.putShort(s)

            copyPbrAtlasBufferFrames(
                cmd, strip.handle(), listOf(PbrAtlasBufferCopy(0L, pyramid.image, 0, 0, 4, 4, mips, 0, 2)),
            )
            val readbackSize = frameBytes
            val readback0 = DeviceBuffer.createHostVisible(shared.device, readbackSize, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
            val readback1 = DeviceBuffer.createHostVisible(shared.device, readbackSize, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
            shared.cleanup.addFirst { readback0.close() }
            shared.cleanup.addFirst { readback1.close() }
            recordReadback(cmd, pyramid.image, 4, 4, mips, 1, 2, readback0.handle())
            copyPbrAtlasBufferFrames(
                cmd, strip.handle(), listOf(PbrAtlasBufferCopy(frameBytes, pyramid.image, 0, 0, 4, 4, mips, 0, 2)),
            )
            recordReadback(cmd, pyramid.image, 4, 4, mips, 1, 2, readback1.handle())
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_HOST_READ_BIT,
            )
            shared.context.enqueueOnEngineEncoder(cmd)
            val out0 = ByteBuffer.allocateDirect(readbackSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            val out1 = ByteBuffer.allocateDirect(readbackSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            readback0.read(out0)
            readback1.read(out1)
            assertEquals(1f, java.lang.Float.float16ToFloat(out0.getShort((16 + 4) * 2)), 1e-3f)
            assertEquals(2f, java.lang.Float.float16ToFloat(out1.getShort((16 + 4) * 2)), 1e-3f)
        }
    }

    @Test
    fun chunkedCopyHandlesMoreThanStackLimitRegionsAccurately() {
        withTestGpu { shared ->
            val cols = 32
            val rows = 16
            val tileSize = 16
            val mips = 5
            val copyCount = 500
            val atlasW = cols * tileSize
            val atlasH = rows * tileSize
            val cmd = shared.context.allocateRecordingCommandBuffer()
            val destination = GpuImage.create2D(
                shared.device, atlasW, atlasH, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                mipLevels = mips, layers = 1,
            )
            shared.cleanup.addFirst { destination.close() }
            transitionAndClear(cmd, destination.image, mips, 1, 0f)

            val frameBytes = (0..<mips).sumOf { level ->
                val s = tileSize shr level
                s.toLong() * s.toLong() * 4L
            }
            val strip = DeviceBuffer.createStaging(shared.device, frameBytes * copyCount)
            shared.cleanup.addFirst { strip.close() }
            val mapped = strip.mapped().order(ByteOrder.LITTLE_ENDIAN)
            val copies = ArrayList<PbrAtlasBufferCopy>(copyCount)
            val frameTexels = (frameBytes / 4L).toInt()
            for (i in 0..<copyCount) {
                val r = (i and 255).toByte()
                val g = ((i ushr 8) and 255).toByte()
                val b = ((i * 7 + 13) and 255).toByte()
                val a = 255.toByte()
                repeat(frameTexels) {
                    mapped.put(r).put(g).put(b).put(a)
                }
                copies.add(
                    PbrAtlasBufferCopy(
                        i * frameBytes, destination.image,
                        (i % cols) * tileSize, (i / cols) * tileSize,
                        tileSize, tileSize, mips, 0, 4,
                    ),
                )
            }
            copyPbrAtlasBufferFrames(cmd, strip.handle(), copies)

            val readbackSize = (0..<mips).sumOf { level ->
                (atlasW shr level).toLong() * (atlasH shr level).toLong() * 4L
            }
            val readback = DeviceBuffer.createHostVisible(shared.device, readbackSize, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
            shared.cleanup.addFirst { readback.close() }
            recordReadback(cmd, destination.image, atlasW, atlasH, mips, 1, 4, readback.handle())
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_HOST_READ_BIT,
            )
            shared.context.enqueueOnEngineEncoder(cmd)
            val result = ByteBuffer.allocateDirect(readbackSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            readback.read(result)

            var mipOffset = 0
            for (level in 0..<mips) {
                val w = atlasW shr level
                val h = atlasH shr level
                val s = tileSize shr level
                for (i in 0..<copyCount) {
                    val x = (i % cols) * s
                    val y = (i / cols) * s
                    val px = mipOffset + (y * w + x) * 4
                    assertEquals(i and 255, result.get(px).toInt() and 255, "copy $i mip $level r")
                    assertEquals((i ushr 8) and 255, result.get(px + 1).toInt() and 255, "copy $i mip $level g")
                    assertEquals((i * 7 + 13) and 255, result.get(px + 2).toInt() and 255, "copy $i mip $level b")
                    assertEquals(255, result.get(px + 3).toInt() and 255, "copy $i mip $level a")
                }
                mipOffset += w * h * 4
            }
        }
    }

    private fun transitionAndClear(cmd: org.lwjgl.vulkan.VkCommandBuffer, image: Long, mips: Int, layers: Int, value: Float) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkImageMemoryBarrier.calloc(1, stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .image(image)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            barrier[0].subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(mips).layerCount(layers)
            VK10.vkCmdPipelineBarrier(
                cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, barrier,
            )
            val range = VkImageSubresourceRange.calloc(1, stack)
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(mips).layerCount(layers)
            val color = VkClearColorValue.calloc(stack)
            for (c in 0..<4) color.float32(c, value)
            VK10.vkCmdClearColorImage(cmd, image, VK10.VK_IMAGE_LAYOUT_GENERAL, color, range)
        }
    }

    private fun recordReadback(
        cmd: org.lwjgl.vulkan.VkCommandBuffer, image: Long, width: Int, height: Int,
        mips: Int, layers: Int, bpp: Int, buffer: Long,
    ) {
        MemoryStack.stackPush().use { stack ->
            val regions = VkBufferImageCopy.calloc(mips * layers, stack)
            var offset = 0L
            var idx = 0
            for (layer in 0..<layers) {
                for (level in 0..<mips) {
                    val w = maxOf(1, width shr level)
                    val h = maxOf(1, height shr level)
                    regions[idx].bufferOffset(offset)
                    regions[idx].imageSubresource()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(level).baseArrayLayer(layer).layerCount(1)
                    regions[idx].imageExtent().set(w, h, 1)
                    offset += w.toLong() * h.toLong() * bpp.toLong()
                    idx++
                }
            }
            VK10.vkCmdCopyImageToBuffer(cmd, image, VK10.VK_IMAGE_LAYOUT_GENERAL, buffer, regions)
        }
    }
}

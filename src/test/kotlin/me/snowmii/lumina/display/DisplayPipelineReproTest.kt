package me.snowmii.lumina.display

import me.snowmii.lumina.session.TRANSPARENT_CLEAR_COLOR
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.copyImageToBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DisplayPipelineReproTest {
    @Test
    fun transparentClearColorHasZeroAlpha() {
        assertEquals(0f, TRANSPARENT_CLEAR_COLOR.x)
        assertEquals(0f, TRANSPARENT_CLEAR_COLOR.y)
        assertEquals(0f, TRANSPARENT_CLEAR_COLOR.z)
        assertEquals(0f, TRANSPARENT_CLEAR_COLOR.w)
    }

    @Test
    fun endToEndExposurePostProcessAndPresentEncode() {
        val width = 256
        val height = 144
        val paperWhite = 128f
        val peak = 1000f
        val headroom = peak / paperWhite
        val bloomStrength = LuminaConfig.bloom.toFloat()
        val tonemapLinear = 7

        withTestGpu { gpu ->
            val device = gpu.device
            val cleanup = gpu.cleanup
            val meter = ExposureMeter(gpu.context).also { cleanup.addFirst { it.close() } }
            val post = PostProcessPass(gpu.context).also { cleanup.addFirst { it.close() } }
            val present = DisplayOutputPass(gpu.context).also { cleanup.addFirst { it.close() } }

            val radiance = GpuImage.create2D(
                device, width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
            ).also { cleanup.addFirst { it.close() } }
            val ui = GpuImage.create2D(
                device, width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
            ).also { cleanup.addFirst { it.close() } }
            val dst = GpuImage.create2D(
                device, width, height, VK10.VK_FORMAT_A2B10G10R10_UNORM_PACK32,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            ).also { cleanup.addFirst { it.close() } }

            val radBytes = width.toLong() * height.toLong() * 8L
            val uiBytes = width.toLong() * height.toLong() * 4L
            val radStage = DeviceBuffer.createHostVisible(device, radBytes, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                .also { cleanup.addFirst { it.close() } }
            val uiStage = DeviceBuffer.createHostVisible(device, uiBytes, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                .also { cleanup.addFirst { it.close() } }
            val linearRead = DeviceBuffer.createHostVisible(device, radBytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                .also { cleanup.addFirst { it.close() } }
            val pqRead = DeviceBuffer.createHostVisible(device, uiBytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                .also { cleanup.addFirst { it.close() } }

            val radBuf = ByteBuffer.allocateDirect(radBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            val half05 = java.lang.Float.floatToFloat16(0.5f)
            val half10 = java.lang.Float.floatToFloat16(1.0f)
            repeat(width * height) {
                radBuf.putShort(half05).putShort(half05).putShort(half05).putShort(half10)
            }
            radBuf.flip()
            radStage.write(radBuf)

            val uiBuf = ByteBuffer.allocateDirect(uiBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            repeat(width * height) { uiBuf.putInt(0) }
            uiBuf.flip()
            uiStage.write(uiBuf)

            val state = ExposureState()
            val radBinding = ImageBinding(radiance.view, radiance.image, VK10.VK_FORMAT_R16G16B16A16_SFLOAT)

            val cmd = gpu.context.allocateRecordingCommandBuffer()
            cmd.transitionToGeneral(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                radiance.image, ui.image, dst.image,
            )
            MemoryStack.stackPush().use { stack ->
                val copy = VkBufferImageCopy.calloc(1, stack)
                copy[0].imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
                copy[0].imageExtent().set(width, height, 1)
                VK10.vkCmdCopyBufferToImage(cmd, radStage.handle(), radiance.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copy)
                VK10.vkCmdCopyBufferToImage(cmd, uiStage.handle(), ui.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copy)
            }
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )

            meter.record(cmd, radBinding, state.generation)
            val worldLinear = post.recordToLinear(
                cmd, radBinding, width, height,
                exposure = 1f, headroom = headroom,
                tonemapOperator = tonemapLinear, bloomStrength = bloomStrength,
            )
            present.encode(
                cmd, DisplayOutputPass.Mode.COMPOSITE_HDR, dst.view, width, height,
                worldLinearView = worldLinear.view, uiView = ui.view, paperWhiteNits = paperWhite,
            )
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT,
            )
            cmd.copyImageToBuffer(worldLinear.image, linearRead.handle(), 0L, width, height)
            cmd.copyImageToBuffer(dst.image, pqRead.handle(), 0L, width, height)
            val token = gpu.context.enqueueOnEngineEncoder(cmd)
            meter.submitted(token)

            val linOut = ByteBuffer.allocateDirect(radBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            val pqOut = ByteBuffer.allocateDirect(uiBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            linearRead.read(linOut)
            pqRead.read(pqOut)
            val linR = java.lang.Float.float16ToFloat(linOut.getShort(0))
            val linG = java.lang.Float.float16ToFloat(linOut.getShort(2))
            val linB = java.lang.Float.float16ToFloat(linOut.getShort(4))
            val pqPacked = pqOut.getInt(0)
            val pqR = (pqPacked and 0x3FF) / 1023f
            meter.poll(state)
            assertTrue(linR > 0.4f, "worldLinear R too low: $linR")
            assertTrue(linG > 0.4f, "worldLinear G too low: $linG")
            assertTrue(linB > 0.4f, "worldLinear B too low: $linB")
            assertTrue(pqR > 0.3f, "pqR too low: $pqR")
            assertTrue(state.hasMeasurement && state.sceneLog2Luminance in -2f..0f, "bad metered reading: ${state.sceneLog2Luminance}")
        }
    }
}

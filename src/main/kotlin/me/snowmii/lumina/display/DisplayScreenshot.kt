package me.snowmii.lumina.display

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.bufferBarrier
import me.snowmii.lumina.vk.commands.copyImageToBuffer
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.vulkan.VK10
import java.nio.ByteBuffer
import java.util.function.Consumer

object DisplayScreenshot {
    private const val OPAQUE_ALPHA_MASK = 0xFF000000.toInt()

    @JvmStatic
    fun tryTake(target: RenderTarget, downscale: Int, callback: Consumer<NativeImage>): Boolean {
        val frameSource = DisplayOutputPass.frameSource ?: return false
        val worldLinearView = frameSource.worldLinearView()
        if (worldLinearView == VK10.VK_NULL_HANDLE) return false
        val pass = frameSource.displayOutput ?: return false
        val context = VulkanContext.getCurrent() ?: return false
        val uiView = (target.colorTextureView as? VulkanGpuTextureView)?.vkImageView() ?: return false
        capture(context, pass, worldLinearView, uiView, target.width, target.height, downscale, callback)
        return true
    }

    private fun capture(
        context: VulkanContext,
        pass: DisplayOutputPass,
        worldLinearView: Long,
        uiView: Long,
        width: Int,
        height: Int,
        downscale: Int,
        callback: Consumer<NativeImage>,
    ) {
        require(downscale > 0 && width > 0 && height > 0 && width % downscale == 0 && height % downscale == 0) {
            "Image size ${width}x$height is not divisible by downscale factor $downscale"
        }
        val device = context.requireVkDevice()
        val encoded = GpuImage.create2D(
            device,
            width,
            height,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        )
        val byteSize = width.toLong() * height.toLong() * Int.SIZE_BYTES
        val readback = try {
            DeviceBuffer.createHostVisible(
                device,
                byteSize,
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                preferCached = true,
            )
        } catch (failure: Throwable) {
            encoded.close()
            throw failure
        }
        val token = try {
            val command = context.allocateRecordingCommandBuffer()
            command.transitionToGeneral(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                encoded.image,
            )
            pass.encode(
                command,
                DisplayOutputPass.Mode.COMPOSITE_SDR,
                encoded.view,
                width,
                height,
                worldLinearView = worldLinearView,
                uiView = uiView,
                headroom = HdrDisplay.headroomRatio(),
                dither = true,
            )
            command.copyImageToBuffer(encoded.image, readback.handle(), 0L, width, height)
            command.bufferBarrier(
                readback.handle(),
                byteSize,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_HOST_READ_BIT,
            )
            context.enqueueOnEngineEncoder(command)
        } catch (failure: Throwable) {
            readback.close()
            encoded.close()
            throw failure
        }
        context.retire(token) {
            try {
                callback.accept(decodeRgba8ToNativeImage(readback.mapped(), width, height, downscale))
            } finally {
                readback.close()
                encoded.close()
            }
        }
    }

    private fun decodeRgba8ToNativeImage(data: ByteBuffer, width: Int, height: Int, downscale: Int): NativeImage {
        val outWidth = width / downscale
        val outHeight = height / downscale
        val image = NativeImage(outWidth, outHeight, false)
        val area = downscale * downscale
        val halfArea = area ushr 1
        for (y in 0 until outHeight) {
            for (x in 0 until outWidth) {
                var r = 0
                var g = 0
                var b = 0
                for (dy in 0 until downscale) {
                    val rowOffset = (y * downscale + dy) * width * Int.SIZE_BYTES
                    for (dx in 0 until downscale) {
                        val offset = rowOffset + (x * downscale + dx) * Int.SIZE_BYTES
                        r += data.get(offset).toInt() and 0xFF
                        g += data.get(offset + 1).toInt() and 0xFF
                        b += data.get(offset + 2).toInt() and 0xFF
                    }
                }
                val red = (r + halfArea) / area
                val green = (g + halfArea) / area
                val blue = (b + halfArea) / area
                image.setPixelABGR(x, y, OPAQUE_ALPHA_MASK or (blue shl 16) or (green shl 8) or red)
            }
        }
        return image
    }
}

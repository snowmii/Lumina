package me.snowmii.lumina.display

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.backend.api.CommandEncoderBackend
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanUtils
import it.unimi.dsi.fastutil.longs.LongList
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.commands.bufferBarrier
import me.snowmii.lumina.vk.commands.copyImage
import me.snowmii.lumina.vk.commands.copyImageToBuffer
import me.snowmii.lumina.vk.commands.createImageView
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushLayout
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.createSampler
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.KHRSwapchain
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDependencyInfo
import org.lwjgl.vulkan.VkFormatProperties
import org.lwjgl.vulkan.VkImageBlit
import org.lwjgl.vulkan.VkImageMemoryBarrier2
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR
import org.lwjgl.vulkan.VkSurfaceFormatKHR
import java.nio.ByteBuffer
import java.util.function.Consumer

interface DisplayFrameSource {
    val displayOutput: DisplayOutputPass?
    fun worldLinearView(): Long
}

class DisplayOutputPass(private val context: VulkanContext) : AutoCloseable {
    enum class Mode(val specId: Int, val pq10Destination: Boolean) {
        COMPOSITE_SDR(0, false), COMPOSITE_HDR(1, true), UI_ONLY_HDR(2, true),
        FG_HUDLESS_SDR(3, false), FG_HUDLESS_HDR(4, true), FG_UI_HDR(5, false),
    }

    private val layout = PushLayout(
        context, VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1, 2),
        listOf(SAMPLED, SAMPLED, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE), PUSH_BYTES,
    )
    private val rgba8Pipeline =
        ComputePipeline(context, "assets/lumina/shaders/present_encode.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private val pq10Pipeline =
        ComputePipeline(context, "assets/lumina/shaders/present_encode_pq10.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private val linearSampler = context.createSampler(VK10.VK_FILTER_LINEAR)
    private val staging = ResizableImage(
        context, usage = VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        dstStage = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, dstAccess = VK10.VK_ACCESS_SHADER_WRITE_BIT,
    )

    fun encode(
        command: VkCommandBuffer, mode: Mode, destinationView: Long, width: Int, height: Int,
        worldLinearView: Long = VK10.VK_NULL_HANDLE, uiView: Long = VK10.VK_NULL_HANDLE,
        paperWhiteNits: Float = HdrDisplay.effectivePaperWhiteNits(), headroom: Float = 1f,
        dither: Boolean = false, swapRedBlue: Boolean = false,
    ) {
        require(worldLinearView != VK10.VK_NULL_HANDLE || uiView != VK10.VK_NULL_HANDLE) { "Display encode needs an input view" }
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        (if (mode.pq10Destination) pq10Pipeline else rgba8Pipeline).bind(command, mode.specId)
        layout.pushDescriptors(command, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, 3) { stack, writes ->
            writes.get()
                .combinedImage(stack, 0, if (worldLinearView != VK10.VK_NULL_HANDLE) worldLinearView else uiView, linearSampler)
            writes.get().combinedImage(stack, 1, if (uiView != VK10.VK_NULL_HANDLE) uiView else worldLinearView, linearSampler)
            writes.get().storageImage(stack, 2, destinationView)
        }
        val flags = (if (dither) FLAG_DITHER else 0) or (if (swapRedBlue) FLAG_SWAP_RB else 0)
        MemoryStack.stackPush().use { stack ->
            layout.pushConstants(
                command,
                stack.malloc(PUSH_BYTES).putFloat(paperWhiteNits).putFloat(headroom.coerceAtLeast(1f)).putInt(flags).flip(),
            )
        }
        VK10.vkCmdDispatch(command, (width + 7) / 8, (height + 7) / 8, 1)
    }

    fun encodeToSwapchainImage(
        command: VkCommandBuffer, mode: Mode, worldLinearView: Long, uiView: Long, swapchainImage: Long,
        swapchainFormat: Int, width: Int, height: Int, paperWhiteNits: Float, headroom: Float = 1f, dither: Boolean = true,
    ) {
        val target = staging.ensure(
            command,
            width,
            height,
            if (mode.pq10Destination) HdrDisplay.HDR_SWAPCHAIN_FORMAT else swapchainFormat,
        )
        encode(
            command,
            mode,
            target.view,
            width,
            height,
            worldLinearView,
            uiView,
            paperWhiteNits,
            headroom,
            dither,
            !mode.pq10Destination && isBgra(swapchainFormat),
        )
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        command.copyImage(
            target.image,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            swapchainImage,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            width,
            height,
        )
    }

    fun copySrgbFlipped(command: VkCommandBuffer, sourceImage: Long, destinationImage: Long, width: Int, height: Int) =
        MemoryStack.stackPush().use { stack ->
            val region = VkImageBlit.calloc(1, stack)
            region[0].srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
            region[0].srcOffsets(0).set(0, 0, 0); region[0].srcOffsets(1).set(width, height, 1)
            region[0].dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
            region[0].dstOffsets(0).set(0, height, 0); region[0].dstOffsets(1).set(width, 0, 1)
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_MEMORY_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            )
            VK10.vkCmdBlitImage(
                command,
                sourceImage,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                destinationImage,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                region,
                VK10.VK_FILTER_NEAREST,
            )
        }

    fun retireStaging() = staging.retire()

    override fun close() {
        staging.close()
        VK10.vkDestroySampler(context.vkDevice, linearSampler, null)
        pq10Pipeline.close(); rgba8Pipeline.close(); layout.close()
    }

    companion object {
        @JvmField
        var frameSource: DisplayFrameSource? = null
        private const val SAMPLED = VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        private const val PUSH_BYTES = 3 * Int.SIZE_BYTES
        private const val FLAG_DITHER = 1
        private const val FLAG_SWAP_RB = 2
        fun isBgra(format: Int) = format == VK10.VK_FORMAT_B8G8R8A8_UNORM || format == VK10.VK_FORMAT_B8G8R8A8_SRGB
    }
}

class SwapchainPresent(private val device: VulkanDevice, private val windowHandle: Long) {
    private var hdrSwapchain = false
    private var sdrFormat = VK10.VK_FORMAT_B8G8R8A8_UNORM
    private var sdrColorSpace = KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
    private var swapchainStorage = false
    private var swapchainViews: LongArray? = null
    private var swapchainViewsFormat = VK10.VK_FORMAT_UNDEFINED

    fun pickSurfaceFormat(surface: Long, formats: VkSurfaceFormatKHR.Buffer, chosen: VkSurfaceFormatKHR?): VkSurfaceFormatKHR? {
        sdrFormat = chosen?.format() ?: formats[0].format()
        sdrColorSpace = chosen?.colorSpace() ?: formats[0].colorSpace()
        var hasHdr10 = false
        for (i in 0..<formats.remaining()) {
            val f = formats[i]
            if (f.format() == HdrDisplay.HDR_SWAPCHAIN_FORMAT && f.colorSpace() == HdrDisplay.HDR_SWAPCHAIN_COLOR_SPACE) hasHdr10 =
                true
        }
        hdrSwapchain = HdrDisplay.probeSurface(hasHdr10, windowHandle)
        swapchainStorage = probeStorage(surface, if (hdrSwapchain) HdrDisplay.HDR_SWAPCHAIN_FORMAT else sdrFormat)
        return null
    }

    fun reconcileMode() {
        hdrSwapchain = HdrDisplay.reconcileActive(windowHandle)
    }

    fun overrideFormat(format: Int) = if (hdrSwapchain) HdrDisplay.HDR_SWAPCHAIN_FORMAT else sdrFormat
    fun overrideColorSpace(colorSpace: Int) = if (hdrSwapchain) HdrDisplay.HDR_SWAPCHAIN_COLOR_SPACE else sdrColorSpace
    fun overrideUsage(usage: Int) =
        if (swapchainStorage) usage or VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT else usage or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT

    fun onSwapchainDestroyed() = destroyViews()

    fun blitFromTexture(
        backend: CommandEncoderBackend, textureView: com.mojang.renderpearl.api.textures.GpuTextureView,
        swapchainImages: LongList, acquireSemaphores: LongArray, currentAcquireSemaphore: Int,
        presentSemaphores: LongArray, currentImageIndex: Int, width: Int, height: Int, outOfDate: Boolean,
    ): Boolean {
        val source = DisplayOutputPass.frameSource
        val worldView = source?.worldLinearView() ?: VK10.VK_NULL_HANDLE
        val hasWorld = worldView != VK10.VK_NULL_HANDLE
        if (!hdrSwapchain && !hasWorld) return false
        check(!outOfDate && currentImageIndex in 0..<swapchainImages.size) { "Swapchain image unavailable ($currentImageIndex)" }
        val mode = when {
            hdrSwapchain && hasWorld -> DisplayOutputPass.Mode.COMPOSITE_HDR
            hdrSwapchain -> DisplayOutputPass.Mode.UI_ONLY_HDR
            else -> DisplayOutputPass.Mode.COMPOSITE_SDR
        }
        val encoder = backend as VulkanCommandEncoder
        val cmd = encoder.allocateAndBeginTransientCommandBuffer()
        val image = swapchainImages.getLong(currentImageIndex)
        val uiView = (textureView as VulkanGpuTextureView).vkImageView()
        val format = if (hdrSwapchain) HdrDisplay.HDR_SWAPCHAIN_FORMAT else sdrFormat
        val pass = checkNotNull(source?.displayOutput) { "Display output pass is not created" }
        val headroom = HdrDisplay.headroomRatio()
        val paperWhite = HdrDisplay.effectivePaperWhiteNits()
        MemoryStack.stackPush().use { stack ->
            val dstView =
                if (swapchainStorage) viewFor(currentImageIndex, image, swapchainImages.size, format) else VK10.VK_NULL_HANDLE
            if (dstView != VK10.VK_NULL_HANDLE) {
                transition(
                    cmd,
                    stack,
                    image,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    0L,
                    0L,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                )
                pass.encode(
                    cmd,
                    mode,
                    dstView,
                    width,
                    height,
                    worldView,
                    uiView,
                    paperWhite,
                    headroom,
                    dither = true,
                    swapRedBlue = !mode.pq10Destination && DisplayOutputPass.isBgra(format),
                )
                transition(
                    cmd,
                    stack,
                    image,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT,
                    0L,
                )
            } else {
                transition(
                    cmd,
                    stack,
                    image,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    0L,
                    0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                )
                pass.encodeToSwapchainImage(
                    cmd,
                    mode,
                    worldView,
                    uiView,
                    image,
                    format,
                    width,
                    height,
                    paperWhite,
                    headroom,
                    dither = true,
                )
                transition(
                    cmd,
                    stack,
                    image,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT,
                    0L,
                )
            }
        }
        VulkanUtils.crashIfFailure(device, VK12.vkEndCommandBuffer(cmd), "Failed to end display present VkCommandBuffer")
        encoder.waitSemaphore(acquireSemaphores[currentAcquireSemaphore], 0L, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT)
        encoder.execute(cmd)
        encoder.signalSemaphore(presentSemaphores[currentImageIndex], 0L, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT)
        return true
    }

    private fun probeStorage(surface: Long, format: Int): Boolean = MemoryStack.stackPush().use { stack ->
        val phys = device.vkDevice().physicalDevice
        val caps = VkSurfaceCapabilitiesKHR.calloc(stack)
        if (KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(phys, surface, caps) != VK10.VK_SUCCESS) return false
        val usage = caps.supportedUsageFlags()
        if ((usage and VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) return false
        val props = VkFormatProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceFormatProperties(phys, format, props)
        (usage and VK10.VK_IMAGE_USAGE_STORAGE_BIT) != 0 && (props.optimalTilingFeatures() and VK10.VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0
    }

    private fun viewFor(index: Int, image: Long, count: Int, format: Int): Long {
        if (swapchainViews == null || swapchainViews!!.size != count || swapchainViewsFormat != format) {
            destroyViews()
            swapchainViews = LongArray(count)
            swapchainViewsFormat = format
        }
        val views = swapchainViews!!
        if (views[index] == VK10.VK_NULL_HANDLE) views[index] = createImageView(device.vkDevice(), image, format, 0, 1, 1)
        return views[index]
    }

    private fun destroyViews() {
        val vk = device.vkDevice()
        swapchainViews?.forEach { if (it != VK10.VK_NULL_HANDLE) VK10.vkDestroyImageView(vk, it, null) }
        swapchainViews = null
        swapchainViewsFormat = VK10.VK_FORMAT_UNDEFINED
    }

    private companion object {
        fun transition(
            cmd: VkCommandBuffer,
            stack: MemoryStack,
            image: Long,
            oldLayout: Int,
            newLayout: Int,
            srcStage: Long,
            srcAccess: Long,
            dstStage: Long,
            dstAccess: Long,
        ) {
            val barrier = VkImageMemoryBarrier2.calloc(1, stack).sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(srcStage).srcAccessMask(srcAccess).dstStageMask(dstStage).dstAccessMask(dstAccess)
                .oldLayout(oldLayout).newLayout(newLayout).srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).image(image)
            barrier.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(
                cmd,
                VkDependencyInfo.calloc(stack).sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO).pImageMemoryBarriers(barrier),
            )
        }
    }
}

object DisplayScreenshot {
    @JvmStatic
    fun tryTake(target: RenderTarget, downscale: Int, callback: Consumer<NativeImage>): Boolean {
        val source = DisplayOutputPass.frameSource ?: return false
        val worldView = source.worldLinearView().takeIf { it != VK10.VK_NULL_HANDLE } ?: return false
        val pass = source.displayOutput ?: return false
        val context = VulkanContext.getCurrent() ?: return false
        val uiView = (target.colorTextureView as? VulkanGpuTextureView)?.vkImageView() ?: return false
        val w = target.width
        val h = target.height
        require(downscale > 0 && w > 0 && h > 0 && w % downscale == 0 && h % downscale == 0)
        val encoded = GpuImage.create2D(
            context.vkDevice,
            w,
            h,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        )
        val bytes = w.toLong() * h.toLong() * Int.SIZE_BYTES
        val readback = try {
            DeviceBuffer.createHostVisible(context.vkDevice, bytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
        } catch (t: Throwable) {
            encoded.close(); throw t
        }
        val token = try {
            val cmd = context.allocateRecordingCommandBuffer()
            cmd.transitionToGeneral(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT, encoded.image)
            pass.encode(
                cmd,
                DisplayOutputPass.Mode.COMPOSITE_SDR,
                encoded.view,
                w,
                h,
                worldView,
                uiView,
                headroom = HdrDisplay.headroomRatio(),
            )
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT,
            )
            cmd.copyImageToBuffer(encoded.image, readback.handle(), 0L, w, h)
            cmd.bufferBarrier(
                readback.handle(),
                bytes,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_HOST_READ_BIT,
            )
            context.enqueueOnEngineEncoder(cmd)
        } catch (t: Throwable) {
            readback.close(); encoded.close(); throw t
        }
        context.retire(token) {
            try {
                callback.accept(decode(readback.mapped(), w, h, downscale))
            } finally {
                readback.close(); encoded.close()
            }
        }
        return true
    }

    private fun decode(data: ByteBuffer, width: Int, height: Int, downscale: Int): NativeImage {
        val outW = width / downscale
        val outH = height / downscale
        val image = NativeImage(outW, outH, false)
        for (y in 0..<outH) for (x in 0..<outW) {
            var r = 0
            var g = 0
            var b = 0
            for (dy in 0..<downscale) for (dx in 0..<downscale) {
                val p = data.getInt(((y * downscale + dy) * width + x * downscale + dx) * 4)
                r += p and 0xFF; g += (p ushr 8) and 0xFF; b += (p ushr 16) and 0xFF
            }
            val n = downscale * downscale
            image.setPixelABGR(x, y, 0xFF000000.toInt() or ((b / n) shl 16) or ((g / n) shl 8) or (r / n))
        }
        return image
    }
}

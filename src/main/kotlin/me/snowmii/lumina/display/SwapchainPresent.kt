package me.snowmii.lumina.display

import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.api.CommandEncoderBackend
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanUtils
import it.unimi.dsi.fastutil.longs.LongList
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
import org.lwjgl.vulkan.VkImageMemoryBarrier2
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR
import org.lwjgl.vulkan.VkSurfaceFormatKHR

class SwapchainPresent(
    private val device: VulkanDevice,
    private val windowHandle: Long,
) {
    private var sdrFormat: Int = VK10.VK_FORMAT_B8G8R8A8_UNORM
    private var sdrColorSpace: Int = KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
    private var sdrProbed: Boolean = false
    private var hdrSwapchain: Boolean = false
    private var hdrSwapchainStorage: Boolean = false
    private var sdrSwapchainStorage: Boolean = false
    private var swapchainViews: LongArray = LongArray(0)
    private var swapchainViewImages: LongArray = LongArray(0)
    private var swapchainViewFormat: Int = VK10.VK_FORMAT_UNDEFINED

    fun pickSurfaceFormat(
        surface: Long,
        formats: VkSurfaceFormatKHR.Buffer,
        sdrDefault: VkSurfaceFormatKHR?,
    ): VkSurfaceFormatKHR? {
        if (sdrDefault != null) {
            sdrFormat = sdrDefault.format()
            sdrColorSpace = sdrDefault.colorSpace()
        } else {
            sdrFormat = VK10.VK_FORMAT_B8G8R8A8_UNORM
            sdrColorSpace = KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
        }
        sdrProbed = true

        var hdrFormat: VkSurfaceFormatKHR? = null
        for (i in 0 until formats.limit()) {
            val candidate = formats[i]
            if (candidate.format() == HdrDisplay.HDR_SWAPCHAIN_FORMAT &&
                candidate.colorSpace() == HdrDisplay.HDR_SWAPCHAIN_COLOR_SPACE
            ) {
                hdrFormat = candidate
                break
            }
        }

        val hdrSupported = probeStorageAndTransfer(surface) && hdrFormat != null
        if (HdrDisplay.probeSurface(hdrSupported, windowHandle) && hdrFormat != null) {
            hdrSwapchain = true
            return hdrFormat
        }
        hdrSwapchain = false
        return null
    }

    fun reconcileMode() {
        hdrSwapchain = HdrDisplay.reconcileActive(windowHandle)
    }

    fun overrideFormat(format: Int): Int =
        if (hdrSwapchain) HdrDisplay.HDR_SWAPCHAIN_FORMAT else if (sdrProbed) sdrFormat else format

    fun overrideColorSpace(colorSpace: Int): Int =
        if (hdrSwapchain) HdrDisplay.HDR_SWAPCHAIN_COLOR_SPACE else if (sdrProbed) sdrColorSpace else colorSpace

    fun overrideUsage(usage: Int): Int {
        val useStorage = if (hdrSwapchain) hdrSwapchainStorage else sdrSwapchainStorage
        return if (useStorage) usage or VK10.VK_IMAGE_USAGE_STORAGE_BIT else usage
    }

    fun onSwapchainDestroyed() {
        destroySwapchainViews()
        DisplayOutputPass.frameSource?.displayOutput?.retireStaging()
    }

    fun blitFromTexture(
        backend: CommandEncoderBackend,
        textureView: GpuTextureView,
        swapchainImages: LongList,
        acquireSemaphores: LongArray,
        currentAcquireSemaphore: Int,
        presentSemaphores: LongArray,
        currentImageIndex: Int,
        swapchainWidth: Int,
        swapchainHeight: Int,
        swapchainOutOfDate: Boolean,
    ): Boolean {
        val frameSource = DisplayOutputPass.frameSource
        val worldLinearView = frameSource?.worldLinearView() ?: VK10.VK_NULL_HANDLE
        val hasWorld = worldLinearView != VK10.VK_NULL_HANDLE
        if (!hdrSwapchain && !hasWorld) return false

        if (swapchainOutOfDate) {
            throw IllegalStateException("Attempt to use out of date swapchain")
        }
        if (currentImageIndex < 0 || currentImageIndex >= swapchainImages.size) {
            throw IllegalStateException("Swapchain image unavailable for index $currentImageIndex")
        }

        val mode = when {
            hdrSwapchain && hasWorld -> DisplayOutputPass.Mode.COMPOSITE_HDR
            hdrSwapchain -> DisplayOutputPass.Mode.UI_ONLY_HDR
            else -> DisplayOutputPass.Mode.COMPOSITE_SDR
        }
        val encoder = backend as VulkanCommandEncoder
        val cmd = encoder.allocateAndBeginTransientCommandBuffer()
        val swapchainImage = swapchainImages.getLong(currentImageIndex)
        val uiView = (textureView as VulkanGpuTextureView).vkImageView()
        val activeFormat = if (hdrSwapchain) HdrDisplay.HDR_SWAPCHAIN_FORMAT else sdrFormat
        val paperWhite = HdrDisplay.effectivePaperWhiteNits()
        val pass = checkNotNull(frameSource?.displayOutput) { "Display output pass is not created" }

        MemoryStack.stackPush().use { stack ->
            val dstView = swapchainViewFor(currentImageIndex, swapchainImage, swapchainImages.size, activeFormat)
            if (dstView != VK10.VK_NULL_HANDLE) {
                transitionSwapchain(
                    cmd, stack, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    0L, 0L,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                )
                pass.encode(
                    cmd, mode, dstView, swapchainWidth, swapchainHeight,
                    worldLinearView = worldLinearView,
                    uiView = uiView,
                    paperWhiteNits = paperWhite,
                    dither = true,
                )
                transitionSwapchain(
                    cmd, stack, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT,
                    0L,
                )
            } else {
                transitionSwapchain(
                    cmd, stack, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    0L, 0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                )
                pass.encodeToSwapchainImage(
                    cmd, mode, worldLinearView, uiView, swapchainImage, activeFormat,
                    swapchainWidth, swapchainHeight, paperWhite, dither = true,
                )
                transitionSwapchain(
                    cmd, stack, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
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

    private fun probeStorageAndTransfer(surface: Long): Boolean {
        val physicalDevice = device.vkDevice().physicalDevice
        MemoryStack.stackPush().use { stack ->
            val caps = VkSurfaceCapabilitiesKHR.calloc(stack)
            if (KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice, surface, caps) != VK10.VK_SUCCESS) {
                hdrSwapchainStorage = false
                sdrSwapchainStorage = false
                return false
            }
            val usageFlags = caps.supportedUsageFlags()
            val surfaceStorage = (usageFlags and VK10.VK_IMAGE_USAGE_STORAGE_BIT) != 0
            sdrSwapchainStorage = surfaceStorage && supportsDirectRgba8Storage(physicalDevice, stack, sdrFormat)

            if ((usageFlags and VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) {
                hdrSwapchainStorage = false
                return false
            }
            val hdrFormatStorage = supportsStorageFormat(physicalDevice, stack, HdrDisplay.HDR_SWAPCHAIN_FORMAT)
            hdrSwapchainStorage = surfaceStorage && hdrFormatStorage
            return hdrFormatStorage
        }
    }

    private fun supportsDirectRgba8Storage(physicalDevice: VkPhysicalDevice, stack: MemoryStack, format: Int): Boolean =
        format == VK10.VK_FORMAT_R8G8B8A8_UNORM && supportsStorageFormat(physicalDevice, stack, format)

    private fun supportsStorageFormat(physicalDevice: VkPhysicalDevice, stack: MemoryStack, format: Int): Boolean {
        val props = VkFormatProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceFormatProperties(physicalDevice, format, props)
        return (props.optimalTilingFeatures() and VK10.VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0
    }

    private fun swapchainViewFor(index: Int, image: Long, imageCount: Int, format: Int): Long {
        val allowStorage = if (hdrSwapchain) hdrSwapchainStorage else sdrSwapchainStorage
        if (!allowStorage) return VK10.VK_NULL_HANDLE
        if (swapchainViews.size != imageCount || swapchainViewFormat != format) {
            destroySwapchainViews()
            swapchainViews = LongArray(imageCount)
            swapchainViewImages = LongArray(imageCount)
            swapchainViewFormat = format
        }
        if (swapchainViews[index] != VK10.VK_NULL_HANDLE && swapchainViewImages[index] == image) {
            return swapchainViews[index]
        }
        if (swapchainViews[index] != VK10.VK_NULL_HANDLE) {
            VK10.vkDestroyImageView(device.vkDevice(), swapchainViews[index], null)
            swapchainViews[index] = VK10.VK_NULL_HANDLE
        }
        MemoryStack.stackPush().use { stack ->
            val info = VkImageViewCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image)
                .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                .format(format)
            info.subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1)
            val out = stack.mallocLong(1)
            if (VK10.vkCreateImageView(device.vkDevice(), info, null, out) != VK10.VK_SUCCESS) {
                if (hdrSwapchain) hdrSwapchainStorage = false else sdrSwapchainStorage = false
                return VK10.VK_NULL_HANDLE
            }
            val view = out[0]
            swapchainViews[index] = view
            swapchainViewImages[index] = image
            return view
        }
    }

    private fun destroySwapchainViews() {
        val views = swapchainViews
        if (views.isEmpty()) return
        swapchainViews = LongArray(0)
        swapchainViewImages = LongArray(0)
        swapchainViewFormat = VK10.VK_FORMAT_UNDEFINED
        for (view in views) {
            if (view != VK10.VK_NULL_HANDLE) {
                VK10.vkDestroyImageView(device.vkDevice(), view, null)
            }
        }
    }

    private companion object {
        fun transitionSwapchain(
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
            val barrier = VkImageMemoryBarrier2.calloc(1, stack).`sType$Default`()
            barrier
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
            barrier.subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1)
            val dependency = VkDependencyInfo.calloc(stack)
                .`sType$Default`()
                .pImageMemoryBarriers(barrier)
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency)
        }
    }
}

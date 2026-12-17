package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import it.unimi.dsi.fastutil.longs.LongList;
import me.snowmii.lumina.frame.HdrDisplay;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(VulkanGpuSurface.class)
public abstract class VulkanGpuSurfaceHdrMixin {
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private long surface;

    @Shadow
    @Final
    private LongList swapchainImages;

    @Shadow
    @Final
    private long[] acquireSemaphores;

    @Shadow
    private int currentAcquireSemaphore;

    @Shadow
    private long[] presentSemaphores;

    @Shadow
    private int currentImageIndex;

    @Shadow
    private int swapchainWidth;

    @Shadow
    private int swapchainHeight;

    @Shadow
    private boolean swapchainOutOfDate;

    @Unique
    private long lumina$windowHandle;

    @Unique
    private int lumina$sdrFormat;

    @Unique
    private boolean lumina$hdrSwapchain;

    @Inject(
        method = "<init>(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;J)V",
        at = @At(
            value = "FIELD",
            target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuSurface;device:Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;",
            opcode = Opcodes.PUTFIELD,
            shift = At.Shift.AFTER
        )
    )
    private void lumina$captureWindowHandle(VulkanDevice device, long windowHandle, CallbackInfo ci) {
        this.lumina$windowHandle = windowHandle;
    }

    @Inject(method = "pickSwapchainSurfaceFormat", at = @At("RETURN"), cancellable = true)
    private void lumina$pickHdrFormat(VkSurfaceFormatKHR.Buffer formats, CallbackInfoReturnable<VkSurfaceFormatKHR> cir) {
        VkSurfaceFormatKHR sdrFormat = cir.getReturnValue();
        lumina$sdrFormat = sdrFormat != null ? sdrFormat.format() : VK10.VK_FORMAT_B8G8R8A8_UNORM;
        VkSurfaceFormatKHR hdrFormat = null;
        for (VkSurfaceFormatKHR candidate : formats) {
            if (candidate.format() == HdrDisplay.HDR_SWAPCHAIN_FORMAT
                && candidate.colorSpace() == HdrDisplay.HDR_SWAPCHAIN_COLOR_SPACE) {
                hdrFormat = candidate;
                break;
            }
        }
        boolean supported = hdrFormat != null && lumina$supportsHdrTransferAndStorage();
        if (HdrDisplay.probeSurface(supported, lumina$windowHandle) && hdrFormat != null) {
            lumina$hdrSwapchain = true;
            cir.setReturnValue(hdrFormat);
        } else {
            lumina$hdrSwapchain = false;
        }
    }

    @Inject(method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V", at = @At("HEAD"))
    private void lumina$reconcileHdrMode(GpuSurface.Configuration configuration, CallbackInfo ci) {
        lumina$hdrSwapchain = HdrDisplay.reconcileActive(lumina$windowHandle);
    }

    @ModifyArg(
        method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageFormat(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"
        ),
        index = 0
    )
    private int lumina$overrideHdrFormat(int format) {
        return lumina$hdrSwapchain ? HdrDisplay.HDR_SWAPCHAIN_FORMAT : (lumina$sdrFormat != 0 ? lumina$sdrFormat : format);
    }

    @ModifyArg(
        method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageColorSpace(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"
        ),
        index = 0
    )
    private int lumina$overrideHdrColorSpace(int colorSpace) {
        return lumina$hdrSwapchain ? HdrDisplay.HDR_SWAPCHAIN_COLOR_SPACE : colorSpace;
    }

    @Inject(method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V", at = @At("TAIL"))
    private void lumina$syncMainTargetAfterConfigure(GpuSurface.Configuration configuration, CallbackInfo ci) {
        HdrDisplay.syncMainTargetFormat();
    }

    @Inject(
        method = "destroySwapchain()V",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkDestroySwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkAllocationCallbacks;)V"
        )
    )
    private void lumina$releaseHdrStaging(CallbackInfo ci) {
        HdrDisplay.onSwapchainDestroyed();
    }

    @Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
    private void lumina$encodeHdrSwapchain(CommandEncoderBackend backend, GpuTextureView textureView, CallbackInfo ci) {
        if (!lumina$hdrSwapchain) return;
        if (swapchainOutOfDate) {
            throw new IllegalStateException("Attempt to use out of date swapchain");
        }
        if (currentImageIndex < 0 || currentImageIndex >= swapchainImages.size()) {
            throw new IllegalStateException("HDR swapchain image unavailable for index " + currentImageIndex);
        }

        VulkanCommandEncoder encoder = (VulkanCommandEncoder) backend;
        VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
        long swapchainImage = swapchainImages.getLong(currentImageIndex);
        long srcView = ((VulkanGpuTextureView) textureView).vkImageView();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            lumina$transitionSwapchain(
                cmd, stack, swapchainImage,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                0L, 0L,
                VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                false
            );
            HdrDisplay.encodeToSwapchain(cmd, srcView, swapchainImage, swapchainWidth, swapchainHeight);
            lumina$transitionSwapchain(
                cmd, stack, swapchainImage,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                0L,
                true
            );
        }

        VulkanUtils.crashIfFailure(device, VK12.vkEndCommandBuffer(cmd), "Failed to end HDR present VkCommandBuffer");
        encoder.waitSemaphore(
            acquireSemaphores[currentAcquireSemaphore], 0L, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT
        );
        encoder.execute(cmd);
        encoder.signalSemaphore(
            presentSemaphores[currentImageIndex], 0L, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT
        );
        ci.cancel();
    }

    @Unique
    private boolean lumina$supportsHdrTransferAndStorage() {
        VkPhysicalDevice physicalDevice = device.vkDevice().getPhysicalDevice();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSurfaceCapabilitiesKHR caps = VkSurfaceCapabilitiesKHR.calloc(stack);
            if (KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice, surface, caps) != VK10.VK_SUCCESS) {
                return false;
            }
            if ((caps.supportedUsageFlags() & VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) {
                return false;
            }
            VkFormatProperties props = VkFormatProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceFormatProperties(physicalDevice, HdrDisplay.HDR_SWAPCHAIN_FORMAT, props);
            return (props.optimalTilingFeatures() & VK10.VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
        }
    }

    @Unique
    private static void lumina$transitionSwapchain(
        VkCommandBuffer cmd,
        MemoryStack stack,
        long image,
        int oldLayout,
        int newLayout,
        long srcStage,
        long srcAccess,
        long dstStage,
        long dstAccess,
        boolean includeMemoryBarrier
    ) {
        VkImageMemoryBarrier2.Buffer barrier = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
        barrier.srcStageMask(srcStage)
            .srcAccessMask(srcAccess)
            .dstStageMask(dstStage)
            .dstAccessMask(dstAccess)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            .image(image);
        VkImageSubresourceRange range = barrier.subresourceRange();
        range.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
            .baseMipLevel(0)
            .levelCount(1)
            .baseArrayLayer(0)
            .layerCount(1);

        VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
            .sType$Default()
            .pImageMemoryBarriers(barrier);
        if (includeMemoryBarrier) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem.srcStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                .srcAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT)
                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT)
                .dstAccessMask(VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT);
            dep.pMemoryBarriers(mem);
        }
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep);
    }
}

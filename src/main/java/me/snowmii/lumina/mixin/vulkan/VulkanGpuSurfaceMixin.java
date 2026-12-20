package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import it.unimi.dsi.fastutil.longs.LongList;
import me.snowmii.lumina.display.SwapchainPresent;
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
public abstract class VulkanGpuSurfaceMixin {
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
    private SwapchainPresent lumina$present;

    @Inject(
        method = "<init>(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;J)V",
        at = @At(
            value = "FIELD",
            target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuSurface;device:Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;",
            opcode = Opcodes.PUTFIELD,
            shift = At.Shift.AFTER
        )
    )
    private void lumina$initPresent(VulkanDevice device, long windowHandle, CallbackInfo ci) {
        this.lumina$present = new SwapchainPresent(device, windowHandle);
    }

    @Inject(method = "pickSwapchainSurfaceFormat", at = @At("RETURN"), cancellable = true)
    private void lumina$pickSurfaceFormat(VkSurfaceFormatKHR.Buffer formats, CallbackInfoReturnable<VkSurfaceFormatKHR> cir) {
        VkSurfaceFormatKHR chosen = lumina$present.pickSurfaceFormat(surface, formats, cir.getReturnValue());
        if (chosen != null) cir.setReturnValue(chosen);
    }

    @Inject(method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V", at = @At("HEAD"))
    private void lumina$reconcileMode(GpuSurface.Configuration configuration, CallbackInfo ci) {
        lumina$present.reconcileMode();
    }

    @ModifyArg(
        method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageFormat(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"
        ),
        index = 0
    )
    private int lumina$overrideFormat(int format) {
        return lumina$present.overrideFormat(format);
    }

    @ModifyArg(
        method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageColorSpace(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"
        ),
        index = 0
    )
    private int lumina$overrideColorSpace(int colorSpace) {
        return lumina$present.overrideColorSpace(colorSpace);
    }

    @ModifyArg(
        method = "configure(Lcom/mojang/renderpearl/api/device/GpuSurface$Configuration;)V",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageUsage(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"
        ),
        index = 0
    )
    private int lumina$overrideUsage(int usage) {
        return lumina$present.overrideUsage(usage);
    }

    @Inject(
        method = "destroySwapchain()V",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkDestroySwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkAllocationCallbacks;)V"
        )
    )
    private void lumina$onSwapchainDestroyed(CallbackInfo ci) {
        lumina$present.onSwapchainDestroyed();
    }

    @Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
    private void lumina$blitPresent(CommandEncoderBackend backend, GpuTextureView textureView, CallbackInfo ci) {
        if (lumina$present.blitFromTexture(
            backend,
            textureView,
            swapchainImages,
            acquireSemaphores,
            currentAcquireSemaphore,
            presentSemaphores,
            currentImageIndex,
            swapchainWidth,
            swapchainHeight,
            swapchainOutOfDate
        )) {
            ci.cancel();
        }
    }
}

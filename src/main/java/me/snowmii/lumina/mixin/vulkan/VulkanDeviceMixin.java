package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.vk.VulkanContext;
import me.snowmii.lumina.vk.memory.VulkanMemory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanDevice.class)
public class VulkanDeviceMixin {
    @Inject(at = @At("TAIL"), method = "<init>")
    private void luminaCaptureVulkanContext(CallbackInfo info) {
        VulkanDevice device = (VulkanDevice) (Object) this;
        VulkanMemory.registerAllocator(device.vkDevice(), device.vma());
        VulkanContext context = VulkanContext.capture(device);
        if (context != null) {
            VulkanContext.register(context);
        }
    }

    @Inject(at = @At("HEAD"), method = "close")
    private void luminaCloseGpu(CallbackInfo info) {
        Lumina.closeGpu();
    }
}

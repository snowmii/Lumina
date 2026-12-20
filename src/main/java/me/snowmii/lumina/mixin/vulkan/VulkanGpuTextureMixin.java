package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import me.snowmii.lumina.vk.memory.GpuMemoryLedger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanGpuTexture.class)
public abstract class VulkanGpuTextureMixin {
    @Shadow
    @Final
    private long vmaAllocation;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void lumina$recordAllocation(VulkanDevice device, int usage, String label, GpuFormat format,
                                         int width, int height, int depthOrLayers, int mipLevels, CallbackInfo ci) {
        GpuMemoryLedger.recordMinecraftTexture(device.vma(), vmaAllocation, label);
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void lumina$releaseAllocation(CallbackInfo ci) {
        GpuMemoryLedger.releaseMinecraftTexture(vmaAllocation);
    }
}

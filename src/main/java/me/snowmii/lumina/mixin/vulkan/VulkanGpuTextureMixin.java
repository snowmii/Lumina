package me.snowmii.lumina.mixin.vulkan;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import me.snowmii.lumina.vk.memory.GpuMemoryLedger;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkImageCreateInfo;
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

    @WrapOperation(
        method = "<init>",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkImageCreateInfo;usage(I)Lorg/lwjgl/vulkan/VkImageCreateInfo;"
        )
    )
    private VkImageCreateInfo lumina$addStorageToRgba16fTargets(
        VkImageCreateInfo info,
        int vkUsage,
        Operation<VkImageCreateInfo> original,
        @Local(argsOnly = true, ordinal = 0) int usage,
        @Local(argsOnly = true) GpuFormat format
    ) {
        if (format == GpuFormat.RGBA16_FLOAT && (usage & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0) {
            vkUsage |= VK10.VK_IMAGE_USAGE_STORAGE_BIT;
        }
        return original.call(info, vkUsage);
    }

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

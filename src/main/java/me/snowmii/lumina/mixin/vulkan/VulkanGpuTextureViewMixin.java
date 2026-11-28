package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.snowmii.lumina.engine.gi.HardwarePathTracer;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanGpuTextureView.class)
public abstract class VulkanGpuTextureViewMixin {
    @Inject(method = "close", at = @At("RETURN"))
    private void lumina$textureViewClosed(CallbackInfo ci) {
        HardwarePathTracer.textureViewClosed();
    }

    @Shadow
    public abstract VulkanGpuTexture texture();

    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VK12;vkCreateImageView(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkImageViewCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"), index = 1)
    @SuppressWarnings("resource")
    private VkImageViewCreateInfo lumina$arrayView(VkImageViewCreateInfo info) {
        if (info.viewType() == VK10.VK_IMAGE_VIEW_TYPE_2D && texture().getDepthOrLayers() > 1) {
            info.viewType(VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY);
            info.subresourceRange().layerCount(texture().getDepthOrLayers());
        }
        return info;
    }
}

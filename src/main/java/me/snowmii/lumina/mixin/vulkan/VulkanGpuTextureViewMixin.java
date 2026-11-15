package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(VulkanGpuTextureView.class)
public abstract class VulkanGpuTextureViewMixin {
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

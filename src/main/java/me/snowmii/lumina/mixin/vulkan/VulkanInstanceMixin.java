package me.snowmii.lumina.mixin.vulkan;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import org.lwjgl.vulkan.EXTSwapchainColorspace;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

@Mixin(VulkanInstance.class)
public abstract class VulkanInstanceMixin {
    @WrapOperation(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;create(IZLjava/util/Set;Ljava/util/Set;)Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;")
    )
    private VulkanDebug lumina$enableSwapchainColorspace(int debugLevel, boolean debugUtils, Set<String> supported, Set<String> enabled, Operation<VulkanDebug> original) {
        if (supported.contains(EXTSwapchainColorspace.VK_EXT_SWAPCHAIN_COLOR_SPACE_EXTENSION_NAME)) {
            enabled.add(EXTSwapchainColorspace.VK_EXT_SWAPCHAIN_COLOR_SPACE_EXTENSION_NAME);
        }
        return original.call(debugLevel, debugUtils, supported, enabled);
    }
}

package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import me.snowmii.lumina.LuminaVkBootstrap;
import me.snowmii.lumina.vk.VulkanFeatureContributions;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Adds Lumina's requirements while retaining vanilla and other mods' additions. */
@Mixin(VulkanBackend.class)
public abstract class VulkanBackendExtensionMixin {
    @WrapOperation(
        method = "createDevice(Lcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanBackend;createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;"
        )
    )
    private static VkDevice luminaCreateDeviceWithExtensions(
        final FeatureSet featureSet,
        final VulkanPhysicalDevice physicalDevice,
        final Operation<VkDevice> original
    ) {
        final FeatureSet merged = featureSet.composite(new FeatureSet(
            "lumina", LuminaVkBootstrap.deviceExtensions(), VulkanFeatureContributions.all()
        ));
        return original.call(merged, physicalDevice);
    }
}

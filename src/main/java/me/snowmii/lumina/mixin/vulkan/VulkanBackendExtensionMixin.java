package me.snowmii.lumina.mixin.vulkan;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import me.snowmii.lumina.LuminaVkBootstrap;
import me.snowmii.lumina.vk.VulkanMemory;
import org.lwjgl.PointerBuffer;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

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
            "lumina", LuminaVkBootstrap.deviceExtensions(), LuminaVkBootstrap.deviceFeatures()
        ));
        return original.call(merged, physicalDevice);
    }

    @WrapOperation(
        method = "createVma",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/util/vma/Vma;vmaCreateAllocator(Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;Lorg/lwjgl/PointerBuffer;)I"
        )
    )
    private static int luminaCreateVmaWithLuminaFlags(
        final VmaAllocatorCreateInfo info,
        final PointerBuffer allocator,
        final Operation<Integer> original,
        @Local(argsOnly = true) final VkDevice device
    ) {
        info.flags(info.flags() | VulkanMemory.requiredAllocatorFlags(device));
        return original.call(info, allocator);
    }
}

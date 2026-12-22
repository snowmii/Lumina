package me.snowmii.lumina.mixin.vulkan;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import me.snowmii.lumina.vk.DeviceFeatures;
import me.snowmii.lumina.vk.memory.VulkanMemory;
import org.lwjgl.PointerBuffer;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(VulkanBackend.class)
public abstract class VulkanBackendExtensionMixin {
    @WrapOperation(
        method = "createDevice(Lcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanBackend;createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;")
    )
    private static VkDevice lumina$createDevice(FeatureSet featureSet, VulkanPhysicalDevice physicalDevice, Operation<VkDevice> original) {
        return original.call(featureSet.composite(DeviceFeatures.deviceFeatureSet(physicalDevice.vkPhysicalDevice())), physicalDevice);
    }

    @WrapOperation(
        method = "createVma",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaCreateAllocator(Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;Lorg/lwjgl/PointerBuffer;)I")
    )
    private static int lumina$createVma(VmaAllocatorCreateInfo info, PointerBuffer allocator, Operation<Integer> original, @Local(argsOnly = true) VkDevice device) {
        info.flags(info.flags() | VulkanMemory.requiredAllocatorFlags(device));
        return original.call(info, allocator);
    }
}

package me.snowmii.lumina.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import me.snowmii.lumina.vk.VulkanContextCapture;
import me.snowmii.lumina.vk.VulkanContext;
import me.snowmii.lumina.vk.VulkanContextListeners;
import me.snowmii.lumina.vk.VulkanContextRegistry;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures live Vulkan handles after {@link VulkanDevice} construction.
 */
@Mixin(VulkanDevice.class)
public class VulkanDeviceMixin {
	@Inject(at = @At("TAIL"), method = "<init>")
	private void luminaCaptureVulkanContext(
		VulkanInstance instance,
		VulkanPhysicalDevice physicalDevice,
		FeatureSet enabledFeatures,
		VkDevice vkDevice,
		long vma,
		CheckpointExtension checkpointExtension,
		CallbackInfo info
	) {
		VulkanContext context = VulkanContextCapture.capture((VulkanDevice) (Object) this, physicalDevice);
		if (context != null) {
			VulkanContextRegistry.register(context);
			VulkanContextListeners.dispatchRegistered(context);
		}
	}
}

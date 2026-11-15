package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import me.snowmii.lumina.vk.VulkanContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanDevice.class)
public class VulkanDeviceMixin {
	@Inject(at = @At("TAIL"), method = "<init>")
	private void luminaCaptureVulkanContext(CallbackInfo info) {
		VulkanContext context = VulkanContext.capture((VulkanDevice) (Object) this);
		if (context != null) {
			VulkanContext.register(context);
		}
	}
}

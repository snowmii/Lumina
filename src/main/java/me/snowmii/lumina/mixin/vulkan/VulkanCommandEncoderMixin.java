package me.snowmii.lumina.mixin.vulkan;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.GpuDeviceLossException;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import me.snowmii.lumina.debug.LuminaFrameProfiler;
import me.snowmii.lumina.vk.GpuBreadcrumbs;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin {
    @Shadow
    @Final
    private CheckpointExtension.CheckpointStorage checkpointStorage;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void lumina$installBreadcrumbs(VulkanDevice device, CallbackInfo ci) {
        GpuBreadcrumbs.install(device, checkpointStorage);
    }

    @WrapOperation(
        method = "submit",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;awaitSubmitCompletion(JJ)Z")
    )
    private boolean lumina$probeSubmitWait(VulkanCommandEncoder encoder, long submitIndex, long timeoutNS,
                                          Operation<Boolean> original) {
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.SUBMIT_WAIT)) {
            return original.call(encoder, submitIndex, timeoutNS);
        } catch (GpuDeviceLossException e) {
            GpuBreadcrumbs.report();
            throw e;
        }
    }
}

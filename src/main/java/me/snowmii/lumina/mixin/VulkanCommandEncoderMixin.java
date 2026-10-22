package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.api.device.GpuDeviceLossException;
import me.snowmii.lumina.LuminaFrameProfiler;
import me.snowmii.lumina.vk.GpuBreadcrumbs;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Separate the frame-resource reuse wait from command submission CPU work. */
@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin {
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

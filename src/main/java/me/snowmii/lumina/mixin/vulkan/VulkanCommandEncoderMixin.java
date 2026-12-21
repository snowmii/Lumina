package me.snowmii.lumina.mixin.vulkan;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.GpuDeviceLossException;
import com.mojang.renderpearl.backend.vulkan.*;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import me.snowmii.lumina.debug.FrameInstrumentation;
import me.snowmii.lumina.vk.debug.GpuBreadcrumbs;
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
        try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.SUBMIT_WAIT)) {
            return original.call(encoder, submitIndex, timeoutNS);
        } catch (GpuDeviceLossException e) {
            GpuBreadcrumbs.report();
            throw e;
        }
    }

    @WrapOperation(
        method = "submit",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanQueue$Submission;close()V")
    )
    private void lumina$probeQueueSubmit(VulkanQueue.Submission submission, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.captureCpu(FrameInstrumentation.Zone.SUBMIT_QUEUE)) {
            original.call(submission);
        }
    }

    @WrapOperation(
        method = "submit",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandPool;reset()V")
    )
    private void lumina$probePoolReset(VulkanCommandPool pool, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.captureCpu(FrameInstrumentation.Zone.SUBMIT_POOL_RESET)) {
            original.call(pool);
        }
    }

    @WrapOperation(
        method = "submit",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/DestructionQueue;rotate()Z")
    )
    private boolean lumina$probeRetirement(DestructionQueue<?> queue, Operation<Boolean> original) {
        try (var ignored = FrameInstrumentation.captureCpu(FrameInstrumentation.Zone.SUBMIT_RETIRE)) {
            return original.call(queue);
        }
    }

    @WrapOperation(
        method = "submit",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanTransientMemory;beginSubmit()V")
    )
    private void lumina$probeTransientMemory(VulkanTransientMemory memory, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.captureCpu(FrameInstrumentation.Zone.SUBMIT_TRANSIENT)) {
            original.call(memory);
        }
    }
}

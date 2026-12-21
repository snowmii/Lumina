package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.debug.FrameInstrumentation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "updateLevelInEngines(Lnet/minecraft/client/multiplayer/ClientLevel;Z)V", at = @At("HEAD"))
    private void lumina$onUpdateLevelInEngines(ClientLevel level, boolean stopSound, CallbackInfo ci) {
        Lumina.onLevelChange(level);
    }

    @WrapMethod(method = "tick")
    private void lumina$probeClientTick(Operation<Void> original) {
        try (var ignored = FrameInstrumentation.captureCpu(FrameInstrumentation.Zone.CLIENT_TICK)) {
            original.call();
        }
    }

    @WrapOperation(
        method = "tick",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;pick(F)V")
    )
    private void lumina$probeTickPick(Minecraft minecraft, float partialTick, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.captureCpu(FrameInstrumentation.Zone.TICK_PICK)) {
            original.call(minecraft, partialTick);
        }
    }

    @Inject(method = "renderFrame", at = @At("HEAD"))
    private void lumina$beginFrameProbe(boolean advanceGameTime, CallbackInfo ci) {
        Lumina.latchFrameState();
        FrameInstrumentation.beginFrame();
    }

    @WrapOperation(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V")
    )
    private void lumina$probeAcquire(GpuSurface surface, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.ACQUIRE)) {
            original.call(surface);
        }
    }

    @Inject(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;pauseIfInactive()V")
    )
    private void lumina$beginGpuFrameProbe(boolean advanceGameTime, CallbackInfo ci) {
        FrameInstrumentation.beginGpuFrame();
    }

    @Inject(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;update()V")
    )
    private void lumina$beginUpdateProbe(boolean advanceGameTime, CallbackInfo ci) {
        FrameInstrumentation.beginUpdate();
    }

    @Inject(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;pick(F)V", shift = At.Shift.AFTER)
    )
    private void lumina$endUpdateProbe(boolean advanceGameTime, CallbackInfo ci) {
        FrameInstrumentation.endUpdate();
    }

    @WrapOperation(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;executePendingTasks()V")
    )
    private void lumina$probeTasks(Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.TASKS)) {
            original.call();
        }
    }

    @WrapOperation(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;blitFromTexture(Lcom/mojang/renderpearl/api/commands/CommandEncoder;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V")
    )
    private void lumina$probeSwapchainBlit(GpuSurface surface, CommandEncoder encoder, GpuTextureView texture, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.SWAPCHAIN_BLIT)) {
            original.call(surface, encoder, texture);
        }
    }

    @WrapOperation(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V")
    )
    private void lumina$probeSubmit(CommandEncoder encoder, Operation<Void> original) {
        FrameInstrumentation.endGpuFrame();
        try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.SUBMIT)) {
            original.call(encoder);
        }
    }

    @WrapOperation(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V")
    )
    private void lumina$probePresent(GpuSurface surface, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.PRESENT)) {
            original.call(surface);
        }
    }

    @WrapOperation(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/FramerateLimiter;limitDisplayFPS(I)V")
    )
    private void lumina$probeLimiter(int limit, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.LIMITER)) {
            original.call(limit);
        }
    }

    @Inject(method = "renderFrame", at = @At("RETURN"))
    private void lumina$endFrameProbe(boolean advanceGameTime, CallbackInfo ci) {
        FrameInstrumentation.endFrame();
    }
}

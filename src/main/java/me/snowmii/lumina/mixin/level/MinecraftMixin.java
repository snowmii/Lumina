package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.vk.debug.FrameInstrumentation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "updateLevelInEngines(Lnet/minecraft/client/multiplayer/ClientLevel;Z)V", at = @At("HEAD"))
    private void lumina$onLevelChange(ClientLevel level, boolean stopSound, CallbackInfo ci) {
        Lumina.session.onLevelChange(level);
    }

    @Inject(method = "renderFrame", at = @At("HEAD"))
    private void lumina$beginFrame(boolean advanceGameTime, CallbackInfo ci) {
        FrameInstrumentation.beginFrame();
    }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;pauseIfInactive()V"))
    private void lumina$beginGpuFrame(boolean advanceGameTime, CallbackInfo ci) { FrameInstrumentation.beginGpuFrame(); }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;update()V"))
    private void lumina$beginUpdate(boolean advanceGameTime, CallbackInfo ci) { FrameInstrumentation.begin("update"); }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;pick(F)V", shift = At.Shift.AFTER))
    private void lumina$endUpdate(boolean advanceGameTime, CallbackInfo ci) { FrameInstrumentation.end(); }

    @WrapOperation(method = "renderFrame", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V"))
    private void lumina$endGpuBeforeSubmit(CommandEncoder encoder, Operation<Void> original) {
        FrameInstrumentation.endGpuFrame();
        try (var ignored = FrameInstrumentation.cpu("submit")) { original.call(encoder); }
    }

    @WrapOperation(method = "renderFrame", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V"))
    private void lumina$timeAcquire(GpuSurface surface, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("acquire")) { original.call(surface); }
    }

    @WrapOperation(method = "renderFrame", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V"))
    private void lumina$timePresent(GpuSurface surface, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("present")) { original.call(surface); }
    }

    @WrapOperation(method = "renderFrame", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/FramerateLimiter;limitDisplayFPS(I)V"))
    private void lumina$timeLimiter(int limit, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("limiter")) { original.call(limit); }
    }

    @Inject(method = "renderFrame", at = @At("RETURN"))
    private void lumina$endFrame(boolean advanceGameTime, CallbackInfo ci) { FrameInstrumentation.endFrame(); }
}

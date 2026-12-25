package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.vk.debug.FrameInstrumentation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.network.PacketProcessor;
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

    @Inject(method = "runTick", at = @At("HEAD"))
    private void lumina$beginFrame(boolean advanceGameTime, CallbackInfo ci) {
        FrameInstrumentation.beginFrame();
    }

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"))
    private void lumina$timePackets(PacketProcessor processor, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("packets")) { original.call(processor); }
    }

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;runAllTasks()V"))
    private void lumina$timeTasks(Minecraft instance, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("tasks")) { original.call(instance); }
    }

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureManager;tick()V"))
    private void lumina$timeTextures(TextureManager manager, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("textures")) { original.call(manager); }
    }

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;tick()V"))
    private void lumina$timeTick(Minecraft instance, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("tick")) { original.call(instance); }
    }

    @Inject(method = "runTick", at = @At("RETURN"))
    private void lumina$endFrame(boolean advanceGameTime, CallbackInfo ci) { FrameInstrumentation.endFrame(); }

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
}

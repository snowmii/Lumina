package me.snowmii.lumina.mixin;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.LuminaFrameProfiler;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Inject(method = "useImprovedTransparency", at = @At("RETURN"), cancellable = true)
    private void lumina$useClassicTransparency(CallbackInfoReturnable<Boolean> cir) {
        if (Lumina.wantsHardwareRays()) cir.setReturnValue(false);
    }

    @Inject(method = "update", at = @At("HEAD"))
    private void lumina$beginUpdateProbe(CallbackInfo ci) {
        LuminaFrameProfiler.beginUpdate();
    }

    @Inject(method = "update", at = @At("RETURN"))
    private void lumina$endUpdateProbe(CallbackInfo ci) {
        LuminaFrameProfiler.endUpdate();
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void lumina$beginExtractProbe(CallbackInfo ci) {
        LuminaFrameProfiler.beginExtract();
    }

    @Inject(method = "extract", at = @At("RETURN"))
    private void lumina$endExtractProbe(CallbackInfo ci) {
        LuminaFrameProfiler.endExtract();
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void lumina$beginRenderProbe(CallbackInfo ci) {
        LuminaFrameProfiler.beginRender();
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void lumina$endRenderProbe(CallbackInfo ci) {
        LuminaFrameProfiler.endRender();
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void lumina$resetWorldRender(CallbackInfo ci) {
        Lumina.resetWorldRender();
    }

    @Inject(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V"
        )
    )
    private void lumina$beginWorldProbe(CallbackInfo ci) {
        LuminaFrameProfiler.beginWorld();
    }

    /** Fallback when mc-dlss world phase is inactive; primary path is BeforeDlssEvaluation. */
    @Inject(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V",
            shift = At.Shift.AFTER
        )
    )
    private void lumina$reconstructSurfaceFallback(CallbackInfo ci) {
        LuminaFrameProfiler.endWorld();
        Lumina.renderWorldIfNeeded();
    }

}

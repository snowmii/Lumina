package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.LuminaFrameProfiler;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.extract.LevelExtractor;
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

    @WrapOperation(
        method = "render",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V")
    )
    private void lumina$probeGuiRender(net.minecraft.client.gui.render.GuiRenderer instance, Operation<Void> original) {
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GUI)) {
            original.call(instance);
        }
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void lumina$beginExtractProbe(CallbackInfo ci) {
        LuminaFrameProfiler.beginExtract();
    }

    @Inject(method = "extract", at = @At("RETURN"))
    private void lumina$endExtractProbe(CallbackInfo ci) {
        LuminaFrameProfiler.endExtract();
    }

    @WrapOperation(
        method = "extract",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V")
    )
    private void lumina$probeLevelExtraction(LevelExtractor extractor, DeltaTracker deltaTracker, Camera camera,
                                             float worldPartialTicks, Operation<Void> original) {
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.EXTRACT_LEVEL)) {
            original.call(extractor, deltaTracker, camera, worldPartialTicks);
        }
    }

    @WrapOperation(
        method = "extract",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V")
    )
    private void lumina$probeGuiExtraction(Gui gui, DeltaTracker deltaTracker, boolean shouldRenderLevel,
                                           boolean resourcesLoaded, Operation<Void> original) {
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.EXTRACT_GUI)) {
            original.call(gui, deltaTracker, shouldRenderLevel, resourcesLoaded);
        }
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

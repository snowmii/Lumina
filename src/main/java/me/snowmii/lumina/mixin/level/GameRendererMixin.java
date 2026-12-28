package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.session.TracedLevelRenderer;
import me.snowmii.lumina.vk.debug.FrameInstrumentation;
import me.snowmii.lumina.setting.LuminaConfig;
import me.snowmii.lumina.setting.SelfMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @WrapWithCondition(method = "render3dHud", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"))
    private boolean lumina$drawFirstPersonHands(GameRenderer instance, CameraRenderState camera, PlayerRenderState player, GpuTextureView depthView) {
        return !Lumina.session.skipsWorldRaster() || LuminaConfig.INSTANCE.getSelfMode() != SelfMode.FULL;
    }

    @Inject(method = "useImprovedTransparency", at = @At("RETURN"), cancellable = true)
    private void lumina$useClassicTransparency(CallbackInfoReturnable<Boolean> cir) {
        if (Lumina.session.skipsWorldRaster()) cir.setReturnValue(false);
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void lumina$beginExtract(CallbackInfo ci) { FrameInstrumentation.begin("extract"); }

    @Inject(method = "extract", at = @At("RETURN"))
    private void lumina$endExtract(CallbackInfo ci) { FrameInstrumentation.end(); }

    @Inject(method = "render", at = @At("HEAD"))
    private void lumina$beginRender(CallbackInfo ci) { FrameInstrumentation.begin("render"); }

    @Inject(method = "render", at = @At("RETURN"))
    private void lumina$endRender(CallbackInfo ci) { FrameInstrumentation.end(); }

    @WrapOperation(
        method = "renderLevel",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V")
    )
    private void lumina$renderWorld(LevelRenderer renderer, GraphicsResourceAllocator allocator, boolean outline, CameraRenderState camera, GpuBufferSlice fog, Vector4f fogColor, boolean sky, boolean keepGizmoDepth, Operation<Void> original) {
        try (var cpu = FrameInstrumentation.cpu("world"); var gpu = FrameInstrumentation.gpu("world")) {
            if (Lumina.session.skipsWorldRaster()) ((TracedLevelRenderer) renderer).lumina$renderTracedWorld();
            else original.call(renderer, allocator, outline, camera, fog, fogColor, sky, keepGizmoDepth);
        }
        Lumina.session.renderWorldIfNeeded();
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
    private void lumina$timeGui(GuiRenderer gui, Operation<Void> original) {
        try (var ignored = FrameInstrumentation.cpu("gui")) { original.call(gui); }
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"))
    private void lumina$drawWorldOverlays(CallbackInfo ci, @Local CameraRenderState camera, @Local GpuBufferSlice fog) {
        try (var ignored = FrameInstrumentation.cpu("overlays")) {
            var target = ((GameRenderer) (Object) this).mainRenderTarget();
            Lumina.session.clearMainIfWorldLinear(target);
            if (Lumina.session.skipsWorldRaster()) ((TracedLevelRenderer) Minecraft.getInstance().levelRenderer).lumina$drawWorldOverlays(target, camera, fog);
        }
    }
}

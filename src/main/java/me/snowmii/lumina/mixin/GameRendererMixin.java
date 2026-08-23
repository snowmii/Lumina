package me.snowmii.lumina.mixin;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void lumina$resetWorldRender(CallbackInfo ci) {
        Lumina.resetWorldRender();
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
        Lumina.renderWorldIfNeeded();
    }
}

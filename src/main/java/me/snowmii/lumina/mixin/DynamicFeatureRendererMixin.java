package me.snowmii.lumina.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RenderTypeFeatureRenderer.class)
public abstract class DynamicFeatureRendererMixin {
    @Inject(method = "getVertexBuilder", at = @At("RETURN"), cancellable = true)
    private void lumina$capture(RenderType type, CallbackInfoReturnable<VertexConsumer> cir) {
        cir.setReturnValue(DynamicGeometryCapture.wrap(this, type, cir.getReturnValue()));
    }

    @Inject(method = "prepareGroup", at = @At("RETURN"))
    private void lumina$finishGroup(CallbackInfo ci) {
        DynamicGeometryCapture.finishConsumers();
    }
}

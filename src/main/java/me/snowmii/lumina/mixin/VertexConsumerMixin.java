package me.snowmii.lumina.mixin;

import me.snowmii.lumina.LuminaRenderState;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import me.snowmii.lumina.engine.geometry.GeometryCapture;

@Mixin(VertexConsumer.class)
public interface VertexConsumerMixin {
    @Redirect(
        method = "putBlockBakedQuad",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/QuadInstance;getLightCoordsWithEmission(II)I"
        )
    )
    private int lumina$packEmissionLevel(QuadInstance instance, int vertex, int emissionLevel) {
        int packedLight = instance.getLightCoordsWithEmission(vertex, emissionLevel);
        int vanillaEmission = Math.max(emissionLevel, LuminaRenderState.lightEmission());
        return LuminaRenderState.packEmission(packedLight, vanillaEmission);
    }

    @Inject(method = "putBlockBakedQuad", at = @At("HEAD"))
    private void lumina$captureBakedQuad(
        float x, float y, float z, BakedQuad quad, QuadInstance instance, CallbackInfo ci
    ) {
        GeometryCapture.record(this, x, y, z, quad, instance);
    }
}

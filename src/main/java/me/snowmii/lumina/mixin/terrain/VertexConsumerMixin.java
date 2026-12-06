package me.snowmii.lumina.mixin.terrain;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import me.snowmii.lumina.LuminaRenderState;
import me.snowmii.lumina.engine.material.Emission;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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
        if (!LuminaRenderState.buildingForRays()) return packedLight;
        return Emission.packVertexLight(packedLight, LuminaRenderState.quadEmission(emissionLevel));
    }

    @Inject(method = "putBlockBakedQuad", at = @At("HEAD"))
    private void lumina$captureBakedQuad(
        float x, float y, float z, BakedQuad quad, QuadInstance instance, CallbackInfo ci
    ) {
        if (!LuminaRenderState.buildingForRays()) return;
        LuminaRenderState.setQuad(quad);
    }

    @Inject(method = "putBlockBakedQuad", at = @At("RETURN"))
    private void lumina$clearBakedQuad(
        float x, float y, float z, BakedQuad quad, QuadInstance instance, CallbackInfo ci
    ) {
        if (!LuminaRenderState.buildingForRays()) return;
        LuminaRenderState.clearQuad();
    }
}

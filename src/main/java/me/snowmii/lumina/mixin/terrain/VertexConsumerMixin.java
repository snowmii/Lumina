package me.snowmii.lumina.mixin.terrain;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import me.snowmii.lumina.materials.Emission;
import me.snowmii.lumina.session.LuminaRenderState;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VertexConsumer.class)
public interface VertexConsumerMixin {
    @Redirect(method = "putBlockBakedQuad", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/QuadInstance;getLightCoordsWithEmission(II)I"))
    private int lumina$packEmissionLevel(QuadInstance instance, int vertex, int emissionLevel) {
        int packed = instance.getLightCoordsWithEmission(vertex, emissionLevel);
        return LuminaRenderState.buildingForRays() ? Emission.packVertexLight(packed, Math.max(LuminaRenderState.quadEmission(), emissionLevel)) : packed;
    }

    @Inject(method = "putBlockBakedQuad", at = @At("HEAD"))
    private void lumina$captureBakedQuad(float x, float y, float z, BakedQuad quad, QuadInstance instance, CallbackInfo ci) {
        if (LuminaRenderState.buildingForRays()) LuminaRenderState.setQuad(quad);
    }

    @Inject(method = "putBlockBakedQuad", at = @At("RETURN"))
    private void lumina$clearBakedQuad(float x, float y, float z, BakedQuad quad, QuadInstance instance, CallbackInfo ci) {
        if (LuminaRenderState.buildingForRays()) LuminaRenderState.clearQuad();
    }
}

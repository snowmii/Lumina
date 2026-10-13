package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.VertexConsumer;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(QuadParticleFeatureRenderer.class)
public abstract class DynamicParticleRendererMixin {
    @WrapOperation(method = "prepareGroup", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;buildLayer(Lnet/minecraft/client/particle/SingleQuadParticle$Layer;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"))
    private void lumina$captureParticles(QuadParticleRenderState state, SingleQuadParticle.Layer layer,
        VertexConsumer consumer, Operation<Void> original) {
        VertexConsumer captured = layer.translucent() ? consumer :
            DynamicGeometryCapture.wrapTexture(consumer, layer.textureAtlasLocation(), true);
        original.call(state, layer, captured);
        DynamicGeometryCapture.finishConsumers();
    }
}

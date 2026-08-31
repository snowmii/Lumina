package me.snowmii.lumina.mixin;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VertexConsumer.class)
public interface VertexConsumerMixin {
    @Inject(method = "putBlockBakedQuad", at = @At("HEAD"))
    private void lumina$captureBakedQuad(
        float x, float y, float z, BakedQuad quad, QuadInstance instance, CallbackInfo ci
    ) {
        me.snowmii.lumina.engine.GeometryCapture.record((Object) this, x, y, z, quad, instance);
    }
}

package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import me.snowmii.lumina.Lumina;
import net.minecraft.client.particle.QuadParticleGroup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(QuadParticleGroup.class)
public abstract class QuadParticleGroupMixin {
    @ModifyExpressionValue(method = "extractRenderState", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/culling/Frustum;pointInFrustum(DDD)Z"))
    private boolean lumina$raysSeeBehindTheCamera(boolean inFrustum) {
        return inFrustum || Lumina.session.skipsWorldRaster();
    }
}

package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.engine.geometry.FeatureCapture;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleRenderStateMixin {
    @Redirect(method = "renderRotatedQuad", at = @At(value = "NEW", target = "(FFFF)Lorg/joml/Quaternionf;"))
    private Quaternionf lumina$quadRotation(float x, float y, float z, float w) {
        return FeatureCapture.particleRotation(x, y, z, w);
    }

    @Redirect(method = "renderVertex", at = @At(value = "NEW", target = "(FFF)Lorg/joml/Vector3f;"))
    private Vector3f lumina$quadCorner(float x, float y, float z) {
        return FeatureCapture.particleCorner(x, y, z);
    }
}

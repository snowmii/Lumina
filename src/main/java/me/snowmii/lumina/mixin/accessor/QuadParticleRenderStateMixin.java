package me.snowmii.lumina.mixin.accessor;

import me.snowmii.lumina.scene.features.ParticleStorageAccess;
import me.snowmii.lumina.scene.features.QuadParticleRenderStateAccess;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleRenderStateMixin implements QuadParticleRenderStateAccess {
    @Shadow @Final private Map<SingleQuadParticle.Layer, ?> particles;

    @Override
    public void lumina$forEachParticle(SingleQuadParticle.Layer layer, QuadParticleRenderState.ParticleConsumer consumer) {
        var storage = particles.get(layer);
        if (storage != null) ((ParticleStorageAccess) storage).lumina$forEachParticle(consumer);
    }
}

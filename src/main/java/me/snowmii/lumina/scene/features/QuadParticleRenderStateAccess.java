package me.snowmii.lumina.scene.features;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;

public interface QuadParticleRenderStateAccess {
    void lumina$forEachParticle(SingleQuadParticle.Layer layer, QuadParticleRenderState.ParticleConsumer consumer);
}

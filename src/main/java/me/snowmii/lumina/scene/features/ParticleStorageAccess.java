package me.snowmii.lumina.scene.features;

import net.minecraft.client.renderer.state.level.QuadParticleRenderState;

public interface ParticleStorageAccess {
    void lumina$forEachParticle(QuadParticleRenderState.ParticleConsumer consumer);
}

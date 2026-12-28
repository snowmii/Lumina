package me.snowmii.lumina.mixin.accessor;

import net.minecraft.client.renderer.state.level.QuadParticleRenderState;

public interface ParticleStorageAccess {
    void lumina$forEachParticle(QuadParticleRenderState.ParticleConsumer consumer);
}

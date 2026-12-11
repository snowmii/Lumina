package me.snowmii.lumina.engine.accel.features

import net.minecraft.client.particle.SingleQuadParticle
import net.minecraft.client.renderer.state.level.QuadParticleRenderState

interface ParticleLayerReader {
    fun `lumina$forEachParticle`(
        layer: SingleQuadParticle.Layer,
        consumer: QuadParticleRenderState.ParticleConsumer,
    )
}

interface ParticleStorageReader {
    fun `lumina$forEachParticle`(consumer: QuadParticleRenderState.ParticleConsumer)
}

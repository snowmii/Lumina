package me.snowmii.lumina.mixin.accessor;

import me.snowmii.lumina.engine.accel.features.ParticleLayerReader;
import me.snowmii.lumina.engine.accel.features.ParticleStorageReader;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleRenderStateAccessor implements ParticleLayerReader {
    @Shadow
    @Final
    private Map<SingleQuadParticle.Layer, ?> particles;

    @Override
    public void lumina$forEachParticle(
        SingleQuadParticle.Layer layer, QuadParticleRenderState.ParticleConsumer consumer
    ) {
        Object storage = this.particles.get(layer);
        if (storage instanceof ParticleStorageReader reader) {
            reader.lumina$forEachParticle(consumer);
        }
    }
}

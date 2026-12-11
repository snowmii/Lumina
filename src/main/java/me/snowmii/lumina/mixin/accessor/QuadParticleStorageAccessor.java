package me.snowmii.lumina.mixin.accessor;

import me.snowmii.lumina.engine.accel.features.ParticleStorageReader;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.client.renderer.state.level.QuadParticleRenderState$Storage")
public abstract class QuadParticleStorageAccessor implements ParticleStorageReader {
    @Shadow
    public abstract void forEachParticle(QuadParticleRenderState.ParticleConsumer consumer);

    @Override
    public void lumina$forEachParticle(QuadParticleRenderState.ParticleConsumer consumer) {
        this.forEachParticle(consumer);
    }
}

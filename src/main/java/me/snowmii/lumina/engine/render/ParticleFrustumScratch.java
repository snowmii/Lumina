package me.snowmii.lumina.engine.render;

import net.minecraft.client.renderer.culling.Frustum;

/** Reuses the particle-only frustum copy while refreshing its source state each extraction. */
public final class ParticleFrustumScratch {
    private Frustum frustum;

    public Frustum current() {
        return frustum;
    }

    public Frustum initialize(Frustum copy) {
        frustum = copy;
        return copy;
    }

    public Frustum updateFrom(Frustum source) {
        if (frustum == null) {
            throw new IllegalStateException("Particle frustum scratch must be initialized first");
        }
        frustum.set(source);
        return frustum;
    }
}

package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.engine.geometry.GeometryCapture;
import me.snowmii.lumina.engine.geometry.RenderSectionRegionRevision;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(RenderSectionRegion.class)
public abstract class RenderSectionRegionRevisionMixin implements RenderSectionRegionRevision {
    @Unique
    private final long lumina$snapshotRevision = GeometryCapture.reserveRevision();

    @Override
    public long lumina$snapshotRevision() {
        return lumina$snapshotRevision;
    }
}

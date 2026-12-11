package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.engine.accel.terrain.SectionMeshingPool;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.SectionBufferBuilderPool;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(SectionBufferBuilderPool.class)
public abstract class SectionBufferBuilderPoolMixin implements SectionMeshingPool {
    @Unique
    private int lumina$packCapacity;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void lumina$capturePackCapacity(List<SectionBufferBuilderPack> packs, CallbackInfo ci) {
        lumina$packCapacity = packs.size();
    }

    @Override
    public int lumina$packCapacity() {
        return lumina$packCapacity;
    }
}

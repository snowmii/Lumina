package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.particle.EmissiveRisingParticle;
import net.minecraft.client.particle.EndRodParticle;
import net.minecraft.client.particle.FlameParticle;
import net.minecraft.client.particle.FlyStraightTowardsParticle;
import net.minecraft.client.particle.FlyTowardsPositionParticle;
import net.minecraft.client.particle.GlowParticle;
import net.minecraft.client.particle.LavaParticle;
import net.minecraft.client.particle.SculkChargeParticle;
import net.minecraft.client.particle.SculkChargePopParticle;
import net.minecraft.client.particle.ShriekParticle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.particle.TotemParticle;
import net.minecraft.client.particle.TrialSpawnerDetectionParticle;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SingleQuadParticle.class)
public abstract class SingleQuadParticleMixin {
    @Shadow protected TextureAtlasSprite sprite;

    @WrapOperation(
        method = "extractRotatedQuad(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lorg/joml/Quaternionf;FFFF)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/particle/SingleQuadParticle;getLightCoords(F)I")
    )
    private int lumina$modifyParticleLightCoords(SingleQuadParticle instance, float partialTick, Operation<Integer> original) {
        int lightCoords = original.call(instance, partialTick);
        if (lumina$isEmissive(instance)) {
            int blockLight = (lightCoords >>> 4) & 15;
            if (blockLight == 0) {
                blockLight = 15;
            }
            return (lightCoords & ~15) | blockLight;
        } else {
            return lightCoords & ~15;
        }
    }

    @Unique
    private boolean lumina$isEmissive(SingleQuadParticle particle) {
        if (particle instanceof FlameParticle
            || particle instanceof LavaParticle
            || particle instanceof GlowParticle
            || particle instanceof TrialSpawnerDetectionParticle
            || particle instanceof FlyTowardsPositionParticle
            || particle instanceof FlyStraightTowardsParticle
            || particle instanceof EmissiveRisingParticle
            || particle instanceof SculkChargeParticle
            || particle instanceof SculkChargePopParticle
            || particle instanceof ShriekParticle
            || particle instanceof TotemParticle
            || particle instanceof EndRodParticle) {
            return true;
        }
        if (this.sprite != null && this.sprite.contents() != null) {
            String path = this.sprite.contents().name().getPath();
            return path.contains("flame")
                || path.contains("lava")
                || path.contains("glow")
                || path.contains("trial_spawner_detection")
                || path.contains("end_rod")
                || path.contains("sculk_soul")
                || path.contains("sculk_charge")
                || path.contains("electric_spark")
                || path.contains("totem_of_undying")
                || path.contains("soul");
        }
        return false;
    }
}

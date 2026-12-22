package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Particle.class)
public abstract class ParticleEmissionMixin {
    @Inject(method = "getLightCoords", at = @At("HEAD"), cancellable = true)
    private void lumina$ownGlowOnly(float partialTick, CallbackInfoReturnable<Integer> cir) {
        if (Lumina.session.skipsWorldRaster()) cir.setReturnValue(0);
    }
}

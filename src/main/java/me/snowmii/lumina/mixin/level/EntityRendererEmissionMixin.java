package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.engine.geometry.SelfEmissionProbe;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntityRenderer.class)
public abstract class EntityRendererEmissionMixin {
    @Inject(method = "getBlockLightLevel", at = @At("HEAD"), cancellable = true)
    private void lumina$zeroAmbientDuringProbe(Entity entity, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (SelfEmissionProbe.probingZeroAmbient) {
            cir.setReturnValue(0);
        }
    }
}

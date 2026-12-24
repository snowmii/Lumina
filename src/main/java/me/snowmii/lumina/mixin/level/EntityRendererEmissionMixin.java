package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.session.LuminaRenderState;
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
    private void lumina$ownGlowOnly(Entity entity, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (LuminaRenderState.seesOnlyOwnLight()) cir.setReturnValue(0);
    }
}

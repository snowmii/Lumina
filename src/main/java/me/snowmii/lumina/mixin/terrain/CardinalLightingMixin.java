package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.LuminaRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.level.CardinalLighting;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(CardinalLighting.class)
public abstract class CardinalLightingMixin {
    @Inject(method = "byFace", at = @At("HEAD"), cancellable = true)
    private void disableCardinalLighting(Direction direction, CallbackInfoReturnable<Float> cir) {
        if (!LuminaRenderState.buildingForRays()) return;
        cir.setReturnValue(1.0F);
    }
}

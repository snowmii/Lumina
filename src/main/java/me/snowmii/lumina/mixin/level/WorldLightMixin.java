package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.session.LuminaRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndLightGetter;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockAndLightGetter.class)
public interface WorldLightMixin {
    @Inject(method = "getBrightness", at = @At("HEAD"), cancellable = true)
    private void lumina$noneWhileCapturing(LightLayer layer, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (LuminaRenderState.seesOnlyOwnLight()) cir.setReturnValue(0);
    }
}

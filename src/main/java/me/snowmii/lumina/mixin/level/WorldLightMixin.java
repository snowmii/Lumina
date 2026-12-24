package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import me.snowmii.lumina.session.LuminaRenderState;
import net.minecraft.world.level.BlockAndLightGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(BlockAndLightGetter.class)
public interface WorldLightMixin {
    @ModifyReturnValue(method = "getBrightness", at = @At("RETURN"))
    private int lumina$noneWhileCapturing(int brightness) {
        return LuminaRenderState.seesOnlyOwnLight() ? 0 : brightness;
    }
}

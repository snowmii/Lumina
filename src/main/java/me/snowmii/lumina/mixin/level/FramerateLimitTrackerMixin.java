package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import me.snowmii.lumina.LuminaConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FramerateLimitTracker.class)
public abstract class FramerateLimitTrackerMixin {
    @Shadow private int framerateLimit;

    @Inject(method = "getFramerateLimit", at = @At("HEAD"), cancellable = true)
    private void lumina$noThrottle(CallbackInfoReturnable<Integer> cir) {
        if (!LuminaConfig.INSTANCE.getEnabled()) return;
        cir.setReturnValue(framerateLimit);
    }
}

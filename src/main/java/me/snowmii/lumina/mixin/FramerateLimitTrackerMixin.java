package me.snowmii.lumina.mixin;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FramerateLimitTracker.class)
public abstract class FramerateLimitTrackerMixin {
    @Shadow private int framerateLimit;

    // Always the configured limit: no 10 fps when minimized or AFK, no 30 fps short-AFK, no 60 fps menu cap.
    @Inject(method = "getFramerateLimit", at = @At("HEAD"), cancellable = true)
    private void lumina$noThrottle(CallbackInfoReturnable<Integer> cir) {
        cir.setReturnValue(framerateLimit);
    }
}

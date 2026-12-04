package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.platform.FramerateLimitTracker;
import com.mojang.blaze3d.platform.FramerateLimitTracker.FramerateThrottleReason;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(FramerateLimitTracker.class)
public abstract class FramerateLimitTrackerMixin {
    @Unique
    private static final boolean lumina$unattendedBench =
        System.getProperty("lumina.reference.directory") != null
            || System.getProperty("lumina.profile.directory") != null
            || System.getProperty("lumina.bench.port") != null;

    @ModifyReturnValue(method = "getThrottleReason", at = @At("RETURN"))
    private FramerateThrottleReason lumina$noIdleThrottleInBenches(FramerateThrottleReason reason) {
        return lumina$unattendedBench && reason != FramerateThrottleReason.OUT_OF_LEVEL_MENU
            ? FramerateThrottleReason.NONE : reason;
    }
}

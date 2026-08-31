package me.snowmii.lumina.mixin;

import me.snowmii.lumina.LuminaFrameProfiler;
import net.minecraft.client.Minecraft;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    /** Matches Minecraft's frameTimeNs interval: update, extraction, pending render tasks, and rendering. */
    @Inject(
        method = "renderFrame",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;pauseIfInactive()V")
    )
    private void lumina$beginFrameProbe(boolean advanceGameTime, CallbackInfo ci) {
        LuminaFrameProfiler.beginFrame();
    }

    @Inject(
        method = "renderFrame",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/client/Minecraft;frameTimeNs:J",
            opcode = Opcodes.PUTFIELD,
            shift = At.Shift.AFTER
        )
    )
    private void lumina$endFrameProbe(boolean advanceGameTime, CallbackInfo ci) {
        LuminaFrameProfiler.endFrame();
    }
}

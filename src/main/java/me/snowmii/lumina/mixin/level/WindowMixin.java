package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.platform.Window;
import org.lwjgl.sdl.SDLVideo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(Window.class)
public abstract class WindowMixin {
    @ModifyArg(
        method = "createWindow(Lcom/mojang/renderpearl/api/device/GpuBackend;IILjava/lang/String;)J",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/device/GpuBackend;createWindow(Ljava/lang/String;IIJ)J"
        ),
        index = 3
    )
    private long lumina$headlessBenchWindowFlags(final long flags) {
        final boolean isRef = System.getProperty("lumina.reference.directory") != null;
        final boolean isBench = System.getProperty("lumina.bench.port") != null;
        if (!isRef && !isBench) return flags;
        if (Boolean.getBoolean("lumina.reference.showWindow") || Boolean.getBoolean("lumina.bench.showWindow")) return flags;
        return flags | SDLVideo.SDL_WINDOW_HIDDEN | SDLVideo.SDL_WINDOW_NOT_FOCUSABLE;
    }
}

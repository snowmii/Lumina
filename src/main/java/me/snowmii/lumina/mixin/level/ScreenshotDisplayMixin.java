package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import me.snowmii.lumina.display.DisplayScreenshot;
import net.minecraft.client.Screenshot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

@Mixin(Screenshot.class)
public abstract class ScreenshotDisplayMixin {
    @Inject(
        method = "takeScreenshot(Lcom/mojang/blaze3d/pipeline/RenderTarget;ILjava/util/function/Consumer;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void lumina$takeDisplayScreenshot(
        RenderTarget target,
        int downscale,
        Consumer<NativeImage> callback,
        CallbackInfo ci
    ) {
        if (DisplayScreenshot.tryTake(target, downscale, callback)) {
            ci.cancel();
        }
    }
}

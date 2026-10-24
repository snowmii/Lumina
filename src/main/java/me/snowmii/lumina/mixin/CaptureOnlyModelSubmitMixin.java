package me.snowmii.lumina.mixin;

import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tags submits created for the first-person body; see CaptureOnlyEntitySubmitMixin. */
@Mixin(ModelFeatureRenderer.Submit.class)
public abstract class CaptureOnlyModelSubmitMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void lumina$tagCaptureOnly(CallbackInfo ci) {
        DynamicGeometryCapture.tagSubmit(this);
    }
}
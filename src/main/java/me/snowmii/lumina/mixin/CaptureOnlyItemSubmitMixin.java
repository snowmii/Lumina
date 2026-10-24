package me.snowmii.lumina.mixin;

import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tags submits created for the first-person body or an emissive item; see DynamicGeometryCapture.tagSubmit. */
@Mixin(ItemFeatureRenderer.Submit.class)
public abstract class CaptureOnlyItemSubmitMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void lumina$tagCaptureOnly(CallbackInfo ci) {
        DynamicGeometryCapture.tagSubmit(this);
    }
}
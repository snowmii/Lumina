package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(ModelFeatureRenderer.class)
public abstract class DynamicModelFeatureRendererMixin {
    @WrapMethod(method = "prepareModel")
    private <S> void lumina$captureModel(ModelFeatureRenderer.Submit<S> submit, Operation<Void> original) {
        DynamicGeometryCapture.beginModel(submit.model(), submit.state(), submit.pose().pose());
        DynamicGeometryCapture.markCaptureOnly(submit);
        try {
            original.call(submit);
        } finally {
            DynamicGeometryCapture.endObject();
        }
    }
}

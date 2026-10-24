package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(ItemFeatureRenderer.class)
public abstract class DynamicItemFeatureRendererMixin {
    @WrapMethod(method = "prepareMainSubmit")
    private void lumina$captureItem(ItemFeatureRenderer.Submit submit, Operation<Void> original) {
        DynamicGeometryCapture.beginRigid(submit.quads(), submit.pose().pose());
        DynamicGeometryCapture.markCaptureOnly(submit);
        try {
            original.call(submit);
        } finally {
            DynamicGeometryCapture.endObject();
        }
    }
}

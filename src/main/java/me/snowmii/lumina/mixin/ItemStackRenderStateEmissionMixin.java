package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import org.spongepowered.asm.mixin.Mixin;

/** Item submits created here carry the emission ItemLightEmissionMixin recorded. */
@Mixin(ItemStackRenderState.class)
public abstract class ItemStackRenderStateEmissionMixin {
    @WrapMethod(method = "submit")
    private void lumina$submitEmission(
        PoseStack poseStack, SubmitNodeCollector submitNodeCollector, int lightCoords, int overlayCoords, int outlineColor,
        Operation<Void> original
    ) {
        Integer emission = ((ItemStackRenderState) (Object) this).getData(DynamicGeometryCapture.ITEM_EMISSION);
        if (emission == null) {
            original.call(poseStack, submitNodeCollector, lightCoords, overlayCoords, outlineColor);
            return;
        }
        DynamicGeometryCapture.submittingEmission(emission);
        try {
            original.call(poseStack, submitNodeCollector, lightCoords, overlayCoords, outlineColor);
        } finally {
            DynamicGeometryCapture.submittingEmission(0);
        }
    }
}

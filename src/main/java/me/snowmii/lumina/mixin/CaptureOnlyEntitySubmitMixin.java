package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;

/** Feature submits created for the first-person body are tagged so they reach the TLAS but not the raster target. */
@Mixin(EntityRenderDispatcher.class)
public abstract class CaptureOnlyEntitySubmitMixin {
    @WrapMethod(method = "submit")
    private <S extends EntityRenderState> void lumina$tagCaptureOnly(
        S renderState, CameraRenderState camera, double x, double y, double z, PoseStack poseStack,
        SubmitNodeCollector submitNodeCollector, Operation<Void> original
    ) {
        if (renderState != DynamicGeometryCapture.getCaptureOnlyState()) {
            original.call(renderState, camera, x, y, z, poseStack, submitNodeCollector);
            return;
        }
        DynamicGeometryCapture.submittingCaptureOnly(true);
        try {
            original.call(renderState, camera, x, y, z, poseStack, submitNodeCollector);
        } finally {
            DynamicGeometryCapture.submittingCaptureOnly(false);
        }
    }
}

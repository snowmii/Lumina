package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import me.snowmii.lumina.engine.accel.features.DirectFeatureSink;
import me.snowmii.lumina.engine.accel.features.FeatureCapture;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ModelPart.class)
public class ModelPartCubePlacementMixin {
    @WrapWithCondition(method = "compile", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/model/geom/ModelPart$Cube;compile(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"))
    private boolean lumina$emitLegacyCube(ModelPart.Cube cube, PoseStack.Pose pose, VertexConsumer consumer,
                                          int light, int overlay, int color) {
        if (consumer instanceof DirectFeatureSink sink) {
            return !FeatureCapture.captureModelCube(cube, pose, sink, null, light, color);
        }
        if (consumer instanceof SpriteCoordinateExpander(
            VertexConsumer delegate, net.minecraft.client.renderer.texture.UvMapping mapping
        ) && delegate instanceof DirectFeatureSink sink) {
            return !FeatureCapture.captureModelCube(cube, pose, sink, mapping, light, color);
        }
        return true;
    }
}

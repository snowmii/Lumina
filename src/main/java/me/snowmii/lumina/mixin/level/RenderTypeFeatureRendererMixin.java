package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.vertex.VertexConsumer;
import me.snowmii.lumina.scene.features.VertexBuilderOverride;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RenderTypeFeatureRenderer.class)
public abstract class RenderTypeFeatureRendererMixin {
    @Inject(method = "getVertexBuilder", at = @At("HEAD"), cancellable = true)
    private void lumina$redirectVertexBuilder(RenderType type, CallbackInfoReturnable<VertexConsumer> cir) {
        if (this instanceof VertexBuilderOverride override) {
            cir.setReturnValue(override.lumina$vertexBuilder(type));
        }
    }
}

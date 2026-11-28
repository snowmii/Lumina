package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.VertexConsumer;
import me.snowmii.lumina.engine.geometry.FeatureCapture;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

@Mixin(RenderTypeFeatureRenderer.class)
public abstract class RenderTypeFeatureRendererMixin<S extends SubmitNode> {
    @Shadow
    protected abstract void buildGroup(FeatureFrameContext context, List<S> submits);

    @WrapMethod(method = "getVertexBuilder")
    private VertexConsumer lumina$captureVertices(RenderType renderType, Operation<VertexConsumer> original) {
        VertexConsumer sink = FeatureCapture.vertexBuilder(renderType);
        return sink != null ? sink : original.call(renderType);
    }

    @WrapMethod(method = "prepareGroup")
    private void lumina$prepareCapture(FeatureFrameContext context, List<S> submits, boolean ordered,
                                       Operation<Void> original) {
        if (FeatureCapture.isCapturingVertices()) {
            buildGroup(context, submits);
        } else {
            original.call(context, submits, ordered);
        }
    }
}

package me.snowmii.lumina.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import me.snowmii.lumina.Lumina;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Optional;

@Mixin(FrontendRenderPass.class)
public abstract class FrontendRenderPassMixin {
    @Unique private boolean lumina$normalPass;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void lumina$findNormalTarget(
        RenderPassBackend backend,
        GpuDeviceBackend device,
        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colorAttachments,
        boolean hasDepthAttachment,
        Runnable onFinish,
        RenderPass.RenderArea renderArea,
        CallbackInfo ci
    ) {
        this.lumina$normalPass = Lumina.luminaRenderer.isNormalPass(colorAttachments);
    }

    @ModifyVariable(
            method = "setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V",
            at = @At("HEAD"),
            argsOnly = true,
            name = "pipeline")
    private CompiledRenderPipeline lumina$useNormalPipeline(CompiledRenderPipeline pipeline) {
        return this.lumina$normalPass ? Lumina.luminaRenderer.normalPipeline(pipeline) : pipeline;
    }

    @Inject(
            method = "setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V",
            at = @At("TAIL"))
    private void lumina$bindMaterialAtlases(CompiledRenderPipeline pipeline, CallbackInfo ci) {
        if (this.lumina$normalPass) {
            Lumina.luminaRenderer.bindMaterialAtlases((RenderPass) (Object) this);
        }
    }
}

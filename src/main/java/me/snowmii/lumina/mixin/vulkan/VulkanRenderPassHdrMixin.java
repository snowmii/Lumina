package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import me.snowmii.lumina.frame.HdrPipelineAccess;
import me.snowmii.lumina.frame.HdrRenderPassAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(VulkanRenderPass.class)
public abstract class VulkanRenderPassHdrMixin implements HdrRenderPassAccess {
    @Unique
    private boolean lumina$rgba16f;

    @Override
    public void lumina$setRgba16f(boolean rgba16f) {
        this.lumina$rgba16f = rgba16f;
    }

    @ModifyVariable(method = "setPipeline", at = @At("HEAD"), argsOnly = true)
    private BackendRenderPipeline lumina$selectHdrPipeline(BackendRenderPipeline pipeline) {
        if (lumina$rgba16f && pipeline instanceof HdrPipelineAccess access) {
            VulkanRenderPipeline variant = access.lumina$rgba16fVariant();
            if (variant != null) return variant;
        }
        return pipeline;
    }
}

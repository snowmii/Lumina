package me.snowmii.lumina.mixin.vulkan;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import me.snowmii.lumina.frame.HdrDisplay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(FrontendRenderPass.class)
public abstract class FrontendRenderPassHdrMixin {
    @WrapOperation(
        method = "setPipeline",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/textures/GpuTexture;getFormat()Lcom/mojang/renderpearl/api/GpuFormat;"
        )
    )
    private GpuFormat lumina$allowRgba8PipelineOnRgba16fTarget(
        GpuTexture texture,
        Operation<GpuFormat> original,
        @Local ColorTargetState state
    ) {
        GpuFormat actual = original.call(texture);
        if (HdrDisplay.getActive() && actual == GpuFormat.RGBA16_FLOAT && state != null && state.format() == GpuFormat.RGBA8_UNORM) {
            return GpuFormat.RGBA8_UNORM;
        }
        return actual;
    }
}

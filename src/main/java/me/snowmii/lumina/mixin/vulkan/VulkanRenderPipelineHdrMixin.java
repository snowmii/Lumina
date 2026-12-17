package me.snowmii.lumina.mixin.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import me.snowmii.lumina.frame.HdrDisplay;
import me.snowmii.lumina.frame.HdrPipelineAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

@Mixin(VulkanRenderPipeline.class)
public abstract class VulkanRenderPipelineHdrMixin implements HdrPipelineAccess {
    @Unique
    private VulkanRenderPipeline lumina$rgba16fVariant;

    @Inject(method = "compile", at = @At("RETURN"))
    private static void lumina$compileRgba16fVariant(
        VulkanDevice device,
        BackendRenderPipeline.CreateInfo createInfo,
        CallbackInfoReturnable<VulkanRenderPipeline> cir
    ) {
        if (!HdrDisplay.getSupported()) return;
        boolean hasRgba8 = false;
        for (ColorTargetState state : createInfo.colorTargetStates()) {
            if (state != null && state.format() == GpuFormat.RGBA8_UNORM) {
                hasRgba8 = true;
                break;
            }
        }
        if (!hasRgba8) return;

        List<ColorTargetState> states = createInfo.colorTargetStates();
        List<ColorTargetState> rewritten = new ArrayList<>(states.size());
        for (ColorTargetState state : states) {
            if (state != null && state.format() == GpuFormat.RGBA8_UNORM) {
                rewritten.add(new ColorTargetState(state.blendFunction(), GpuFormat.RGBA16_FLOAT, state.writeMask()));
            } else {
                rewritten.add(state);
            }
        }
        BackendRenderPipeline.CreateInfo hdrInfo = new BackendRenderPipeline.CreateInfo(
            createInfo.name() + " (RGBA16F)",
            createInfo.shaders(),
            createInfo.vertexBuffers(),
            createInfo.attribBindings(),
            createInfo.uniforms(),
            createInfo.pushConstantsSize(),
            createInfo.depthStencilState(),
            createInfo.polygonMode(),
            createInfo.cull(),
            List.copyOf(rewritten),
            createInfo.primitiveTopology()
        );
        VulkanRenderPipeline variant = VulkanRenderPipeline.compile(device, hdrInfo);
        ((HdrPipelineAccess) (Object) cir.getReturnValue()).lumina$setRgba16fVariant(variant);
    }

    @Override
    public void lumina$setRgba16fVariant(VulkanRenderPipeline variant) {
        this.lumina$rgba16fVariant = variant;
    }

    @Override
    public VulkanRenderPipeline lumina$rgba16fVariant() {
        return lumina$rgba16fVariant;
    }

    @Inject(method = "destroy", at = @At("TAIL"))
    private void lumina$destroyHdrVariant(CallbackInfo ci) {
        if (lumina$rgba16fVariant != null) {
            lumina$rgba16fVariant.destroy();
            lumina$rgba16fVariant = null;
        }
    }
}

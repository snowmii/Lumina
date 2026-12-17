package me.snowmii.lumina.mixin.vulkan;

import com.mojang.blaze3d.pipeline.MainTarget;
import com.mojang.renderpearl.api.GpuFormat;
import me.snowmii.lumina.frame.HdrDisplay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(MainTarget.class)
public abstract class MainTargetHdrMixin {
    @ModifyArg(
        method = "<init>(II)V",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;<init>(Ljava/lang/String;Lcom/mojang/renderpearl/api/GpuFormat;Lcom/mojang/renderpearl/api/GpuFormat;)V"
        ),
        index = 1
    )
    private static GpuFormat lumina$upgradeMainTargetToRgba16f(GpuFormat format) {
        return HdrDisplay.getActive() ? GpuFormat.RGBA16_FLOAT : format;
    }
}

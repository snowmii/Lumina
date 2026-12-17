package me.snowmii.lumina.mixin.vulkan;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.GpuFormat;
import me.snowmii.lumina.frame.HdrMainTargetAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(RenderTarget.class)
public abstract class RenderTargetHdrMixin implements HdrMainTargetAccess {
    @Shadow
    @Final
    @Mutable
    protected GpuFormat colorFormat;

    @Override
    public void lumina$setColorFormat(GpuFormat format) {
        this.colorFormat = format;
    }
}

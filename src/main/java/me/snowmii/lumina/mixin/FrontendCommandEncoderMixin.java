package me.snowmii.lumina.mixin;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import me.snowmii.lumina.Lumina;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(FrontendCommandEncoder.class)
public abstract class FrontendCommandEncoderMixin {
    @ModifyVariable(
            method = "createRenderPass(Lcom/mojang/renderpearl/api/commands/RenderPassDescriptor;)Lcom/mojang/renderpearl/api/commands/RenderPass;",
            at = @At("HEAD"),
            argsOnly = true,
            name = "descriptor")
    private RenderPassDescriptor lumina$attachNormalTarget(RenderPassDescriptor descriptor) {
        return Lumina.luminaRenderer.attachNormalTarget(descriptor);
    }
}

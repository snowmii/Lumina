package me.snowmii.lumina.mixin;

import me.snowmii.lumina.LuminaRenderState;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.render.AltModelBlockRendererImpl", remap = false)
public class AltModelBlockRendererMixin {
    @Shadow
    private BlockState blockState;

    @Inject(method = "transform", at = @At("RETURN"), remap = false)
    private void lumina$encodeIndigoEmission(MutableQuadView quad, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            return;
        }

        int emission = Math.max(blockState.getLightEmission(), quad.emissive() ? 15 : 0);
        for (int i = 0; i < 4; i++) {
            quad.lightmap(i, LuminaRenderState.packEmission(quad.lightmap(i), emission));
        }
    }
}

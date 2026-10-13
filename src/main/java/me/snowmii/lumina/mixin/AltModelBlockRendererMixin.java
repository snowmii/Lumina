package me.snowmii.lumina.mixin;

import me.snowmii.lumina.LuminaRenderState;
import me.snowmii.lumina.LuminaConfig;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Coerce;

@Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.render.AltModelBlockRendererImpl", remap = false)
public class AltModelBlockRendererMixin {
    @Shadow
    private BlockState blockState;

    // Indigo owns its AO setting separately from ModelBlockRenderer. Skip its
    // lighting before tinting, exactly as the Sodium adapter does.
    @Inject(method = "shadeQuad", at = @At("HEAD"), cancellable = true, remap = false)
    private void lumina$unlitTerrain(
        @Coerce Object quad,
        boolean ao, boolean emissive, boolean vanillaShade, CallbackInfo ci
    ) {
        if (LuminaConfig.INSTANCE.getEnabled()) ci.cancel();
    }

    @Inject(method = "transform", at = @At("RETURN"), remap = false)
    private void lumina$encodeIndigoEmission(MutableQuadView quad, CallbackInfoReturnable<Boolean> cir) {
        if (!LuminaConfig.INSTANCE.getEnabled() || !cir.getReturnValueZ()) {
            return;
        }

        org.joml.Vector3fc faceNormal = quad.faceNormal();
        float nx = 0, ny = 0, nz = 0;
        if (faceNormal != null) {
            nx = faceNormal.x();
            ny = faceNormal.y();
            nz = faceNormal.z();
        } else {
            float ux = quad.x(1) - quad.x(0);
            float uy = quad.y(1) - quad.y(0);
            float uz = quad.z(1) - quad.z(0);
            float vx = quad.x(2) - quad.x(0);
            float vy = quad.y(2) - quad.y(0);
            float vz = quad.z(2) - quad.z(0);
            nx = uy * vz - uz * vy;
            ny = uz * vx - ux * vz;
            nz = ux * vy - uy * vx;
        }
        int packedNormal = LuminaRenderState.packNormalOct(nx, ny, nz);
        int emission = Math.max(blockState.getLightEmission(), quad.emissive() ? 15 : 0);
        for (int i = 0; i < 4; i++) {
            quad.lightmap(i, LuminaRenderState.packEmissionAndNormal(quad.lightmap(i), emission, packedNormal));
        }
    }
}

package me.snowmii.lumina.mixin.terrain;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import me.snowmii.lumina.LuminaRenderState;
import me.snowmii.lumina.engine.material.EmissiveSprites;
import me.snowmii.lumina.engine.material.TerrainLayerRule;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.impl.client.indigo.renderer.mesh.MutableQuadViewImpl;
import net.fabricmc.fabric.impl.client.indigo.renderer.render.AltModelBlockRendererImpl;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.render.AltModelBlockRendererImpl", remap = false)
public class AltModelBlockRendererMixin {
    @Shadow
    private BlockState blockState;

    // Indigo owns its AO setting separately from ModelBlockRenderer. Skip its
    // lighting before tinting.
    @WrapWithCondition(
        method = "transform",
        at = @At(value = "INVOKE", target = "Lnet/fabricmc/fabric/impl/client/indigo/renderer/render/AltModelBlockRendererImpl;shadeQuad(Lnet/fabricmc/fabric/impl/client/indigo/renderer/mesh/MutableQuadViewImpl;ZZZ)V"),
        remap = false
    )
    private boolean lumina$unlitTerrain(
        AltModelBlockRendererImpl renderer, MutableQuadViewImpl quad, boolean ao, boolean emissive, boolean vanillaShade
    ) {
        return !LuminaRenderState.buildingForRays();
    }

    @ModifyReturnValue(method = "transform", at = @At("RETURN"), remap = false)
    private boolean lumina$encodeIndigoEmission(boolean kept, MutableQuadView quad) {
        if (!kept || !LuminaRenderState.buildingForRays()) {
            return kept;
        }

        if (quad.chunkLayer() == ChunkSectionLayer.TRANSLUCENT && !TerrainLayerRule.keepsTranslucent(blockState)) {
            quad.chunkLayer(ChunkSectionLayer.CUTOUT);
        }

        int rawEmission = Math.max(blockState.getLightEmission(), quad.emissive() ? 15 : 0);
        int emission = 0;
        if (rawEmission > 0) {
            float u = (quad.u(0) + quad.u(1) + quad.u(2) + quad.u(3)) * 0.25f;
            float v = (quad.v(0) + quad.v(1) + quad.v(2) + quad.v(3)) * 0.25f;
            if (EmissiveSprites.isEmissive(blockState, u, v)) {
                emission = rawEmission;
            }
        }
        for (int i = 0; i < 4; i++) {
            quad.lightmap(i, LuminaRenderState.packEmission(quad.lightmap(i), emission));
        }
        return true;
    }
}

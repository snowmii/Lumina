package me.snowmii.lumina.mixin.terrain;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import me.snowmii.lumina.LuminaRenderState;
import me.snowmii.lumina.engine.material.Emission;
import me.snowmii.lumina.engine.material.TerrainBlockRules;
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
        // Apparently labpbr does NOT tell us what things are translucent.
        // so this is here to make sure that we don't put random shit into translucent layer
        if (quad.chunkLayer() == ChunkSectionLayer.TRANSLUCENT && !TerrainBlockRules.keepsTranslucent(blockState)) {
            quad.chunkLayer(ChunkSectionLayer.CUTOUT);
        }

        Emission.packIndigoQuadEmission(quad, blockState);
        return true;
    }
}

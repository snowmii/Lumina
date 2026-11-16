package me.snowmii.lumina.mixin.terrain;

import com.mojang.blaze3d.vertex.VertexSorting;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.engine.geometry.GeometryCapture;
import me.snowmii.lumina.engine.geometry.RenderSectionRegionRevision;
import me.snowmii.lumina.engine.material.TerrainLayerOutput;
import me.snowmii.lumina.engine.material.TerrainLayerRule;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionCompiler.class)
public abstract class SectionCompilerMixin {
    @ModifyArg(
        method = "compile",
        index = 0,
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;tesselateBlock(Lnet/minecraft/client/renderer/block/BlockQuadOutput;FFFLnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;J)V"
        )
    )
    private BlockQuadOutput lumina$terrainLayers(
        BlockQuadOutput output,
        float x,
        float y,
        float z,
        BlockAndTintGetter level,
        BlockPos pos,
        BlockState state,
        BlockStateModel model,
        long seed
    ) {
        boolean moveTranslucent = LuminaConfig.INSTANCE.getEnabled() && !TerrainLayerRule.keepsTranslucent(state);
        return moveTranslucent ? new TerrainLayerOutput(output, state) : output;
    }

    @Inject(method = "compile", at = @At("HEAD"))
    private void lumina$beginGeometryCapture(
        SectionPos sectionPos,
        RenderSectionRegion region,
        VertexSorting vertexSorting,
        SectionBufferBuilderPack builders,
        CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        if (Lumina.luminaRenderer.isCaptureLevel(region.getLightEngine()) &&
            Lumina.luminaRenderer.wantsSectionCapture(sectionPos)) {
            long sourceRevision = GeometryCapture.beginMeshCapture(((RenderSectionRegionRevision) region).lumina$snapshotRevision());
            Lumina.luminaRenderer.markSectionCaptureStarted(sectionPos, sourceRevision, region.getLightEngine());
        }
    }

    @Inject(method = "compile", at = @At("RETURN"))
    private void lumina$captureHardwareRayScene(
        SectionPos sectionPos,
        RenderSectionRegion region,
        VertexSorting vertexSorting,
        SectionBufferBuilderPack builders,
        CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        var canonical = GeometryCapture.finish();
        if (canonical.getSourceRevision() != Long.MIN_VALUE) {
            Lumina.luminaRenderer.captureSection(sectionPos, region, cir.getReturnValue(), canonical);
        }
    }
}

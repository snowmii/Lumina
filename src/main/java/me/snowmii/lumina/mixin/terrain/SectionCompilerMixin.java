package me.snowmii.lumina.mixin.terrain;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.engine.accel.RayOnlySectionCompiler;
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
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.renderer.chunk.VisibilitySet;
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

    @WrapOperation(
        method = "compile",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/MeshData;sortQuads(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexSorting;)Lcom/mojang/blaze3d/vertex/MeshData$SortState;"
        )
    )
    private MeshData.SortState lumina$skipRayOnlySort(
        MeshData mesh,
        ByteBufferBuilder buffer,
        VertexSorting sorting,
        Operation<MeshData.SortState> original
    ) {
        return (Object) this instanceof RayOnlySectionCompiler ? null : original.call(mesh, buffer, sorting);
    }

    @WrapOperation(
        method = "compile",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/VisGraph;resolve()Lnet/minecraft/client/renderer/chunk/VisibilitySet;"
        )
    )
    private VisibilitySet lumina$skipRayOnlyVisibility(VisGraph graph, Operation<VisibilitySet> original) {
        return (Object) this instanceof RayOnlySectionCompiler ? new VisibilitySet() : original.call(graph);
    }

    @Inject(method = "compile", at = @At("HEAD"))
    private void lumina$beginGeometryCapture(
        SectionPos sectionPos,
        RenderSectionRegion region,
        VertexSorting vertexSorting,
        SectionBufferBuilderPack builders,
        CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        long sourceRevision = ((RenderSectionRegionRevision) region).lumina$snapshotRevision();
        if (Lumina.luminaRenderer.beginSectionCapture(sectionPos, sourceRevision, region.getLightEngine())) {
            GeometryCapture.beginMeshCapture(sourceRevision);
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

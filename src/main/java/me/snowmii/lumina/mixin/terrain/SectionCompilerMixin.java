package me.snowmii.lumina.mixin.terrain;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import me.snowmii.lumina.engine.accel.terrain.RayOnlySectionCompiler;
import me.snowmii.lumina.engine.material.TerrainBlockRules;
import me.snowmii.lumina.engine.material.TerrainLayerOutput;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(SectionCompiler.class)
public abstract class SectionCompilerMixin {
    @ModifyExpressionValue(
        method = "compile",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;hasBlockEntity()Z")
    )
    private boolean lumina$collectBlockEntities(boolean hasBlockEntity) {
        return hasBlockEntity && !((Object) this instanceof RayOnlySectionCompiler);
    }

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
        boolean moveTranslucent = (Object) this instanceof RayOnlySectionCompiler
            && model.hasMaterialFlag(BakedQuad.FLAG_TRANSLUCENT)
            && !TerrainBlockRules.keepsTranslucent(state);
        return moveTranslucent ? new TerrainLayerOutput(output) : output;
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
}

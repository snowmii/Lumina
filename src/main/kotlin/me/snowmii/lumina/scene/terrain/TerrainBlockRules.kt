package me.snowmii.lumina.scene.terrain

import com.mojang.blaze3d.vertex.QuadInstance
import me.snowmii.lumina.materials.BlockAtlasIngest
import net.minecraft.client.renderer.block.BlockQuadOutput
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.world.level.block.BaseCoralPlantTypeBlock
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.GrowingPlantBlock
import net.minecraft.world.level.block.HalfTransparentBlock
import net.minecraft.world.level.block.HangingRootsBlock
import net.minecraft.world.level.block.IceBlock
import net.minecraft.world.level.block.LeavesBlock
import net.minecraft.world.level.block.SporeBlossomBlock
import net.minecraft.world.level.block.StainedGlassPaneBlock
import net.minecraft.world.level.block.SugarCaneBlock
import net.minecraft.world.level.block.TransparentBlock
import net.minecraft.world.level.block.VegetationBlock
import net.minecraft.world.level.block.VineBlock
import net.minecraft.world.level.block.WaterloggedTransparentBlock
import net.minecraft.world.level.block.WebBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.Fluids

object TerrainBlockRules {
    @JvmStatic
    fun isGlassPane(state: BlockState): Boolean =
        state.block == Blocks.GLASS_PANE || state.block is StainedGlassPaneBlock

    fun isGlassCube(state: BlockState): Boolean =
        (state.block is TransparentBlock && state.block !is WaterloggedTransparentBlock) || state.block is IceBlock

    /** Some packs give clear glass no see-through colour; it then stays a cutout and is no interface. */
    fun isGlassInterface(state: BlockState): Boolean =
        isGlassCube(state) && (state.block != Blocks.GLASS || BlockAtlasIngest.clearGlassTranslucent != false)

    fun isWater(state: BlockState): Boolean = state.fluidState.type.isSame(Fluids.WATER)

    private fun isInterface(state: BlockState): Boolean = state.block is HalfTransparentBlock || isGlassPane(state)

    /** A light like the nether portal, seen through where its texture is. */
    fun blendsGlow(state: BlockState): Boolean = state.lightEmission > 0 && !isInterface(state) && !isWater(state)

    @JvmStatic
    fun keepsTranslucent(state: BlockState): Boolean = isInterface(state) || blendsGlow(state)

    fun isThinSheet(state: BlockState): Boolean = !state.canOcclude() && when (state.block) {
        is VegetationBlock, is LeavesBlock, is GrowingPlantBlock, is VineBlock,
        is SugarCaneBlock, is HangingRootsBlock, is SporeBlossomBlock, is WebBlock, is BaseCoralPlantTypeBlock,
            -> true

        else -> false
    }
}

class TerrainLayerOutput(private val delegate: BlockQuadOutput) : BlockQuadOutput {
    override fun put(x: Float, y: Float, z: Float, quad: BakedQuad, instance: QuadInstance) {
        val info = quad.materialInfo()
        if (info.layer() != ChunkSectionLayer.TRANSLUCENT) {
            delegate.put(x, y, z, quad, instance)
            return
        }
        val moved = BakedQuad(
            quad.position0(), quad.position1(), quad.position2(), quad.position3(),
            quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(),
            quad.direction(),
            BakedQuad.MaterialInfo(
                info.sprite(), ChunkSectionLayer.CUTOUT, info.itemRenderType(), info.itemGlintRenderType(),
                info.itemGlintSpecialRenderType(), info.tintIndex(), info.shadeDirectionOverride(), info.lightEmission(),
            ),
        )
        delegate.put(x, y, z, moved, instance)
    }
}

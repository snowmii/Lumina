package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.vertex.QuadInstance
import net.minecraft.client.renderer.block.BlockQuadOutput
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.world.level.block.HalfTransparentBlock
import net.minecraft.world.level.block.IronBarsBlock
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.state.BlockState

object TerrainLayerRule {
    @JvmStatic
    fun keepsTranslucent(state: BlockState): Boolean {
        val block = state.block
        return block is HalfTransparentBlock || block is IronBarsBlock || block is LiquidBlock
    }

    @JvmStatic
    fun layer(state: BlockState, layer: ChunkSectionLayer): ChunkSectionLayer =
        if (layer == ChunkSectionLayer.TRANSLUCENT && !keepsTranslucent(state)) ChunkSectionLayer.CUTOUT else layer
}

class TerrainLayerOutput(private val delegate: BlockQuadOutput, private val state: BlockState) : BlockQuadOutput {
    override fun put(x: Float, y: Float, z: Float, quad: BakedQuad, instance: QuadInstance) {
        val info = quad.materialInfo()
        val layer = TerrainLayerRule.layer(state, info.layer())
        if (layer == info.layer()) {
            delegate.put(x, y, z, quad, instance)
            return
        }
        val moved = BakedQuad(
            quad.position0(), quad.position1(), quad.position2(), quad.position3(),
            quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(),
            quad.direction(),
            BakedQuad.MaterialInfo(
                info.sprite(), layer, info.itemRenderType(), info.itemGlintRenderType(),
                info.itemGlintSpecialRenderType(), info.tintIndex(), info.shadeDirectionOverride(), info.lightEmission(),
            ),
        )
        delegate.put(x, y, z, moved, instance)
    }
}

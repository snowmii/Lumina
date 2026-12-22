package me.snowmii.lumina.scene.terrain

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FaceFlagsCaptureTest {
    @BeforeTest
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    @Test
    fun stateBasedWaterAndGlassAndThinSheetRules() {
        assertTrue(TerrainBlockRules.isWater(Blocks.WATER.defaultBlockState()))
        assertFalse(TerrainBlockRules.isWater(Blocks.GLASS.defaultBlockState()))
        assertTrue(TerrainBlockRules.isGlassCube(Blocks.GLASS.defaultBlockState()))
        assertTrue(TerrainBlockRules.isGlassPane(Blocks.GLASS_PANE.defaultBlockState()))
        assertTrue(TerrainBlockRules.keepsTranslucent(Blocks.GLASS_PANE.defaultBlockState()))
        val waterloggedFence = Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true)
        assertTrue(TerrainBlockRules.isWater(waterloggedFence))
        assertTrue(TerrainBlockRules.isThinSheet(Blocks.OAK_LEAVES.defaultBlockState()))
        assertFalse(TerrainBlockRules.isThinSheet(Blocks.STONE.defaultBlockState()))
    }
}

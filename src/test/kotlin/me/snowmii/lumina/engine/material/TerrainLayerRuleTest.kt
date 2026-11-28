package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.vertex.QuadInstance
import net.minecraft.client.renderer.block.BlockQuadOutput
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.Direction
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerrainLayerRuleTest {
    companion object {
        /** Block states need Minecraft's version and registries bootstrapped first. */
        init {
            net.minecraft.SharedConstants.tryDetectVersion()
            net.minecraft.server.Bootstrap.bootStrap()
        }

        private val unsafe: sun.misc.Unsafe = sun.misc.Unsafe::class.java
            .getDeclaredField("theUnsafe")
            .apply { isAccessible = true }
            .get(null) as sun.misc.Unsafe
    }

    @Test
    fun nonDielectricTranslucentBecomesCutout() {
        for (block in listOf(Blocks.OAK_LEAVES, Blocks.FLOWER_POT, Blocks.OAK_DOOR)) {
            val state = block.defaultBlockState()
            assertFalse(TerrainLayerRule.keepsTranslucent(state), "$block is not a dielectric")
            assertEquals(ChunkSectionLayer.CUTOUT, TerrainLayerRule.layer(state, ChunkSectionLayer.TRANSLUCENT), "$block")
        }
    }

    @Test
    fun dielectricsAndLiquidsKeepTranslucent() {
        for (block in listOf<Block>(Blocks.STAINED_GLASS.red(), Blocks.GLASS, Blocks.ICE, Blocks.GLASS_PANE, Blocks.WATER)) {
            val state = block.defaultBlockState()
            assertTrue(TerrainLayerRule.keepsTranslucent(state), "$block keeps TRANSLUCENT")
            assertEquals(ChunkSectionLayer.TRANSLUCENT, TerrainLayerRule.layer(state, ChunkSectionLayer.TRANSLUCENT), "$block")
        }
    }

    @Test
    fun otherLayersAreUnchanged() {
        val stone = Blocks.STONE.defaultBlockState()
        assertEquals(ChunkSectionLayer.SOLID, TerrainLayerRule.layer(stone, ChunkSectionLayer.SOLID))
        assertEquals(ChunkSectionLayer.CUTOUT, TerrainLayerRule.layer(stone, ChunkSectionLayer.CUTOUT))
    }

    @Test
    fun outputMovesOnlyNonDielectricTranslucentQuads() {
        val seen = ArrayList<BakedQuad>()
        val sink = BlockQuadOutput { _, _, _, quad, _ -> seen += quad }
        val translucent = quad(ChunkSectionLayer.TRANSLUCENT)
        val solid = quad(ChunkSectionLayer.SOLID)

        val leaves = TerrainLayerOutput(sink, Blocks.OAK_LEAVES.defaultBlockState())
        leaves.put(0f, 0f, 0f, translucent, QuadInstance())
        leaves.put(0f, 0f, 0f, solid, QuadInstance())
        assertEquals(ChunkSectionLayer.CUTOUT, seen[0].materialInfo().layer())
        assertEquals(translucent.position0(), seen[0].position0())
        assertEquals(translucent.packedUV2(), seen[0].packedUV2())
        assertEquals(ChunkSectionLayer.SOLID, seen[1].materialInfo().layer())

        seen.clear()
        val glass = TerrainLayerOutput(sink, Blocks.STAINED_GLASS.red().defaultBlockState())
        glass.put(0f, 0f, 0f, translucent, QuadInstance())
        assertEquals(ChunkSectionLayer.TRANSLUCENT, seen[0].materialInfo().layer())
    }

    private inline fun <reified T : Any> unread(): T =
        T::class.java.cast(unsafe.allocateInstance(T::class.java))

    private fun quad(layer: ChunkSectionLayer): BakedQuad {
        val info = BakedQuad.MaterialInfo(unread(), layer, unread(), unread(), unread(), -1, null, 0)
        return BakedQuad(
            Vector3f(0f, 0f, 0f), Vector3f(1f, 0f, 0f), Vector3f(1f, 1f, 0f), Vector3f(0f, 1f, 0f),
            1L, 2L, 3L, 4L, Direction.NORTH, info,
        )
    }
}

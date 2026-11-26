package me.snowmii.lumina.engine.geometry

import me.snowmii.lumina.engine.accel.packHwSectionAccel
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThinSheetCaptureTest {
    companion object {
        /** Block states need Minecraft's version and registries (SoundEvents, Blocks) bootstrapped first. */
        init {
            net.minecraft.SharedConstants.tryDetectVersion()
            net.minecraft.server.Bootstrap.bootStrap()
        }
    }

    private val faceQuad = floatArrayOf(
        4f, 4f, 5f,
        4f, 5f, 5f,
        4f, 5f, 6f,
        4f, 4f, 6f,
    )
    private val faceUvs = floatArrayOf(0.2f, 0.2f, 0.3f, 0.2f, 0.3f, 0.3f, 0.2f, 0.3f)
    private val behindFace = BlockPos(3, 4, 5)

    private fun capture(behind: BlockState): PackedTriangles {
        val region = region(mapOf(behindFace to behind))
        lateinit var packed: PackedTriangles
        captureSectionQuads(region, BlockPos.ZERO, publish = { borrowed ->
            packed = PackedTriangles(borrowed.count, borrowed.posUvLight.copyOf(), borrowed.meta.copyOf())
        }) { consumer ->
            consumer.accept(
                ChunkSectionLayer.SOLID, faceQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0,
            )
        }
        return packed
    }

    private fun region(states: Map<BlockPos, BlockState>): BlockAndTintGetter =
        Proxy.newProxyInstance(
            BlockAndTintGetter::class.java.classLoader,
            arrayOf(BlockAndTintGetter::class.java),
        ) { _, method, args ->
            check(method.name == "getBlockState") { "unexpected ${method.name}" }
            states[(args[0] as BlockPos).immutable()] ?: Blocks.AIR.defaultBlockState()
        } as BlockAndTintGetter

    @Test
    fun quadOfNonOccludingBlockIsThinSheet() {
        val packed = capture(Blocks.OAK_LEAVES.defaultBlockState())
        assertEquals(2, packed.count)
        assertTrue(PackedTriangles.thin(packed.meta[0]))
        assertTrue(PackedTriangles.thin(packed.meta[1]))
        val flags = TriangleRecord.flags(packHwSectionAccel(packed).attrs, 0)
        assertEquals(TriangleRecord.FLAG_THIN, flags and TriangleRecord.FLAG_THIN)
    }

    @Test
    fun fullStoneFaceIsNotThinSheet() {
        val packed = capture(Blocks.STONE.defaultBlockState())
        assertFalse(PackedTriangles.thin(packed.meta[0]))
        assertFalse(PackedTriangles.thin(packed.meta[1]))
        val flags = TriangleRecord.flags(packHwSectionAccel(packed).attrs, 0)
        assertEquals(0, flags and TriangleRecord.FLAG_THIN)
    }
}

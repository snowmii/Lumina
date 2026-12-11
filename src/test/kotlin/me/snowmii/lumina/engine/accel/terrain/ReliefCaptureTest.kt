package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.SectionAccelArrays
import me.snowmii.lumina.engine.accel.terrain.captureSectionQuads
import me.snowmii.lumina.engine.accel.terrain.packHwSectionAccel
import me.snowmii.lumina.engine.material.labpbr.ReliefSprite
import me.snowmii.lumina.engine.material.labpbr.ReliefSpriteTable
import me.snowmii.lumina.setting.ReliefMode
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.SlabBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.SlabType
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

class ReliefCaptureTest {
    companion object {
        init {
            net.minecraft.SharedConstants.tryDetectVersion()
            net.minecraft.server.Bootstrap.bootStrap()
        }
    }

    private val spriteTable = ReliefSpriteTable.of(
        256, 256,
        listOf(
            ReliefSprite(16, 16, 16, 16, TriangleRecord.RELIEF_MODE_SHARP),
            ReliefSprite(48, 16, 16, 16, TriangleRecord.RELIEF_MODE_SMOOTH),
        ),
    )

    private val sharpUvs = floatArrayOf(
        16f / 256f, 16f / 256f,
        16f / 256f, 32f / 256f,
        32f / 256f, 32f / 256f,
        32f / 256f, 16f / 256f,
    )

    private val southFace = floatArrayOf(
        4f, 5f, 6f,
        4f, 4f, 6f,
        5f, 4f, 6f,
        5f, 5f, 6f,
    )

    private val stone = Blocks.STONE.defaultBlockState()
    private val glass = Blocks.GLASS.defaultBlockState()
    private val bottomSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM)
    private val carpet = Blocks.MOSS_CARPET.defaultBlockState()

    private fun region(states: Map<BlockPos, BlockState>): BlockAndTintGetter =
        Proxy.newProxyInstance(
            BlockAndTintGetter::class.java.classLoader,
            arrayOf(BlockAndTintGetter::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBlockState" -> states[(args[0] as BlockPos).immutable()] ?: Blocks.AIR.defaultBlockState()
                else -> error("unexpected ${method.name}")
            }
        } as BlockAndTintGetter

    private fun capture(
        states: Map<BlockPos, BlockState>,
        vertices: FloatArray = southFace,
        uvs: FloatArray = sharpUvs,
        mode: ReliefMode = ReliefMode.AUTO,
    ): SectionAccelArrays {
        lateinit var accel: SectionAccelArrays
        captureSectionQuads(
            region(states),
            BlockPos.ZERO,
            publish = { borrowed -> accel = packHwSectionAccel(borrowed) },
            reliefMode = mode,
            reliefSprites = spriteTable,
        ) { consumer ->
            consumer.accept(ChunkSectionLayer.SOLID, vertices.copyOf(), uvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        return accel
    }

    @Test
    fun loneCubeHasAllEdgesOpenAndUsesNonOpaqueSolidGeometry() {
        val accel = capture(mapOf(BlockPos(4, 4, 5) to stone))
        assertEquals(0, accel.opaqueTriCount)
        assertEquals(2, accel.nonOpaqueTriCount)
        assertEquals(1, accel.nonOpaqueQuadCount)
        val flags = accel.flags(0)
        assertEquals(TriangleRecord.LAYER_SOLID, flags and TriangleRecord.LAYER_MASK)
        assertEquals(
            TriangleRecord.RELIEF_MODE_SHARP,
            (flags and TriangleRecord.RELIEF_MODE_MASK) ushr TriangleRecord.RELIEF_MODE_SHIFT,
        )
        assertEquals(TriangleRecord.RELIEF_OPEN_EDGES_MASK, flags and TriangleRecord.RELIEF_OPEN_EDGES_MASK)
    }

    @Test
    fun solidAndPartialOccluderNeighborsCloseEdgesWhileGlassLeavesEdgeOpen() {
        val states = mapOf(
            BlockPos(4, 4, 5) to stone,
            BlockPos(3, 4, 5) to stone,
            BlockPos(5, 4, 5) to glass,
            BlockPos(4, 5, 5) to bottomSlab,
            BlockPos(4, 3, 5) to stone,
        )
        val accel = capture(states)
        val openEdges = accel.flags(0) and TriangleRecord.RELIEF_OPEN_EDGES_MASK
        assertEquals(TriangleRecord.FLAG_RELIEF_OPEN_POS_U, openEdges)
    }

    @Test
    fun edgeCoveredByABlockInFrontStaysClosedSoRaysCannotCarveBehindIt() {
        val accel = capture(mapOf(BlockPos(4, 4, 5) to stone, BlockPos(4, 5, 6) to stone))
        val openEdges = accel.flags(0) and TriangleRecord.RELIEF_OPEN_EDGES_MASK
        assertEquals(3, openEdges.countOneBits())
    }

    @Test
    fun partialBlocksAndInsetFacesStayHardwareOpaque() {
        val slabTop = floatArrayOf(
            4f, 4.5f, 5f,
            4f, 4.5f, 6f,
            5f, 4.5f, 6f,
            5f, 4.5f, 5f,
        )
        val topAccel = capture(mapOf(BlockPos(4, 4, 5) to bottomSlab), vertices = slabTop)
        assertEquals(2, topAccel.opaqueTriCount)
        assertEquals(0, topAccel.nonOpaqueTriCount)

        val carpetTop = floatArrayOf(
            4f, 4.0625f, 5f,
            4f, 4.0625f, 6f,
            5f, 4.0625f, 6f,
            5f, 4.0625f, 5f,
        )
        val carpetAccel = capture(mapOf(BlockPos(4, 4, 5) to carpet), vertices = carpetTop)
        assertEquals(2, carpetAccel.opaqueTriCount)
        assertEquals(0, carpetAccel.nonOpaqueTriCount)

        val insetSouth = floatArrayOf(
            4f, 5f, 5.75f,
            4f, 4f, 5.75f,
            5f, 4f, 5.75f,
            5f, 5f, 5.75f,
        )
        val insetAccel = capture(mapOf(BlockPos(4, 4, 5) to stone), vertices = insetSouth)
        assertEquals(2, insetAccel.opaqueTriCount)
        assertEquals(0, insetAccel.nonOpaqueTriCount)
    }

    @Test
    fun subSpriteUvAndReliefModeOffStayHardwareOpaque() {
        val halfUv = floatArrayOf(
            16f / 256f, 16f / 256f,
            16f / 256f, 24f / 256f,
            32f / 256f, 24f / 256f,
            32f / 256f, 16f / 256f,
        )
        val subAccel = capture(mapOf(BlockPos(4, 4, 5) to stone), uvs = halfUv)
        assertEquals(2, subAccel.opaqueTriCount)
        assertEquals(0, subAccel.flags(0) and TriangleRecord.RELIEF_MODE_MASK)

        val offAccel = capture(mapOf(BlockPos(4, 4, 5) to stone), mode = ReliefMode.OFF)
        assertEquals(2, offAccel.opaqueTriCount)
        assertEquals(0, offAccel.flags(0) and TriangleRecord.RELIEF_MODE_MASK)
    }

    @Test
    fun reliefModeOverrideOverridesAutoClassification() {
        val accel = capture(mapOf(BlockPos(4, 4, 5) to stone), mode = ReliefMode.SMOOTH)
        assertEquals(
            TriangleRecord.RELIEF_MODE_SMOOTH,
            (accel.flags(0) and TriangleRecord.RELIEF_MODE_MASK) ushr TriangleRecord.RELIEF_MODE_SHIFT,
        )
    }
}

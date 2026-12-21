package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.MeshBucket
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

    private fun capture(behind: BlockState): MeshBucket {
        val region = region(mapOf(behindFace to behind))
        lateinit var mesh: MeshBucket
        captureSectionQuads(region, BlockPos.ZERO, publish = { mesh = it }) { consumer ->
            consumer.accept(
                ChunkSectionLayer.SOLID, faceQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0,
            )
        }
        return mesh
    }

    private fun region(states: Map<BlockPos, BlockState>): BlockAndTintGetter =
        Proxy.newProxyInstance(
            BlockAndTintGetter::class.java.classLoader,
            arrayOf(BlockAndTintGetter::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBlockState" -> states[(args[0] as BlockPos).immutable()] ?: Blocks.AIR.defaultBlockState()
                "getBrightness" -> 15
                else -> error("unexpected ${method.name}")
            }
        } as BlockAndTintGetter

    @Test
    fun quadOfNonOccludingBlockIsThinSheet() {
        val mesh = capture(Blocks.OAK_LEAVES.defaultBlockState())
        assertEquals(2, mesh.triangleCount)
        assertTrue(mesh.isThin(0))
        assertTrue(mesh.isThin(1))
        assertEquals(TriangleRecord.FLAG_THIN, mesh.flags(0) and TriangleRecord.FLAG_THIN)
    }

    @Test
    fun fullStoneFaceIsNotThinSheet() {
        val mesh = capture(Blocks.STONE.defaultBlockState())
        assertFalse(mesh.isThin(0))
        assertFalse(mesh.isThin(1))
        assertEquals(0, mesh.flags(0) and TriangleRecord.FLAG_THIN)
    }

    @Test
    fun singleSidedCutoutGetsReversedTwinWithOppositeNormal() {
        val region = region(mapOf(behindFace to Blocks.OAK_LEAVES.defaultBlockState()))
        lateinit var mesh: MeshBucket
        captureSectionQuads(region, BlockPos.ZERO, publish = { mesh = it }) { consumer ->
            consumer.accept(
                ChunkSectionLayer.CUTOUT, faceQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0,
            )
        }
        assertEquals(4, mesh.triangleCount)
        assertEquals(2, mesh.recordCount)
        val frontNormal = FloatArray(3)
        val backNormal = FloatArray(3)
        val d = mesh.vertices
        val stride = MeshBucket.FLOATS_PER_TRIANGLE
        TriangleRecord.geometricNormal(d[0], d[1], d[2], d[3], d[4], d[5], d[6], d[7], d[8], frontNormal)
        TriangleRecord.geometricNormal(
            d[2 * stride], d[2 * stride + 1], d[2 * stride + 2],
            d[2 * stride + 3], d[2 * stride + 4], d[2 * stride + 5],
            d[2 * stride + 6], d[2 * stride + 7], d[2 * stride + 8],
            backNormal,
        )
        assertEquals(-frontNormal[0], backNormal[0], 1e-6f)
        assertEquals(-frontNormal[1], backNormal[1], 1e-6f)
        assertEquals(-frontNormal[2], backNormal[2], 1e-6f)
    }

    @Test
    fun alreadyTwoSidedCutoutDoesNotDuplicateEvenWithRotatedCornersAndMirroredUvs() {
        val region = region(
            mapOf(
                behindFace to Blocks.OAK_LEAVES.defaultBlockState(),
                BlockPos(4, 4, 5) to Blocks.OAK_LEAVES.defaultBlockState(),
            ),
        )
        val oppositeQuad = floatArrayOf(
            4f, 4f, 6f,
            4f, 5f, 6f,
            4f, 5f, 5f,
            4f, 4f, 5f,
        )
        val mirroredUvs = floatArrayOf(0.3f, 0.2f, 0.2f, 0.2f, 0.2f, 0.3f, 0.3f, 0.3f)
        lateinit var mesh: MeshBucket
        captureSectionQuads(region, BlockPos.ZERO, publish = { mesh = it }) { consumer ->
            consumer.accept(ChunkSectionLayer.CUTOUT, faceQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
            consumer.accept(ChunkSectionLayer.CUTOUT, oppositeQuad.copyOf(), mirroredUvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        assertEquals(4, mesh.triangleCount)
    }

    @Test
    fun cutoutOverlayOnSolidBlockStaysSingleSided() {
        val region = region(mapOf(behindFace to Blocks.GRASS_BLOCK.defaultBlockState()))
        val overlayUvs = floatArrayOf(0.5f, 0.2f, 0.6f, 0.2f, 0.6f, 0.3f, 0.5f, 0.3f)
        lateinit var mesh: MeshBucket
        captureSectionQuads(region, BlockPos.ZERO, publish = { mesh = it }) { consumer ->
            consumer.accept(ChunkSectionLayer.SOLID, faceQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
            consumer.accept(ChunkSectionLayer.CUTOUT, faceQuad.copyOf(), overlayUvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        assertEquals(4, mesh.triangleCount)
    }
}


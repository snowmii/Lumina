package me.snowmii.lumina.scene.terrain

import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.quads
import me.snowmii.lumina.setting.ReliefMode
import net.minecraft.SharedConstants
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.client.renderer.block.MovingBlockRenderState
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.server.Bootstrap
import net.minecraft.util.ARGB
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.MultifaceBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.TheEndPortalBlockEntity
import net.minecraft.world.level.block.state.BlockState
import org.joml.Matrix4f
import org.joml.Vector3f
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SectionCaptureTest {
    private companion object {
        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        val block = BlockPos(4, 4, 4)
        val everywhereOpen = rain { _, _ -> 0 }
        val dry = object : RainProbe {
            override fun rainsAt(pos: BlockPos) = false
            override fun lowestOpenY(x: Int, z: Int) = 0
        }

        fun rain(lowestOpen: (Int, Int) -> Int) = object : RainProbe {
            override fun rainsAt(pos: BlockPos) = true
            override fun lowestOpenY(x: Int, z: Int) = lowestOpen(x, z)
        }
    }

    private class Face(val layer: ChunkSectionLayer, val corners: FloatArray, val glow: Int = 0)

    private val top = floatArrayOf(4f, 5f, 4f, 4f, 5f, 5f, 5f, 5f, 5f, 5f, 5f, 4f)
    private val south = floatArrayOf(4f, 5f, 5f, 4f, 4f, 5f, 5f, 4f, 5f, 5f, 5f, 5f)
    private val uvs = floatArrayOf(0.25f, 0.25f, 0.25f, 0.5f, 0.5f, 0.5f, 0.5f, 0.25f)

    private fun capture(blocks: Map<BlockPos, Block>, vararg faces: Face, rain: RainProbe = dry): MeshBucket =
        captureSection(blocks, faces, rain).mesh

    private fun captureSection(
        blocks: Map<BlockPos, Block>, faces: Array<out Face> = emptyArray(), rain: RainProbe = dry, drawn: List<BlockEntity> = emptyList(),
    ) = captureStates(blocks.mapValues { it.value.defaultBlockState() }, faces, rain, drawn)

    private fun captureStates(
        blocks: Map<BlockPos, BlockState>, faces: Array<out Face>, rain: RainProbe = dry, drawn: List<BlockEntity> = emptyList(),
    ): SectionBuildPacket {
        val region = Proxy.newProxyInstance(
            BlockAndTintGetter::class.java.classLoader, arrayOf(BlockAndTintGetter::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBlockState" -> blocks[(args[0] as BlockPos).immutable()] ?: Blocks.AIR.defaultBlockState()
                "getBrightness" -> 0
                else -> error("unexpected ${method.name}")
            }
        } as BlockAndTintGetter
        val results = SectionCompiler.Results()
        results.blockEntities += drawn
        val storage = ArrayList<ByteBufferBuilder>()
        try {
            for ((layer, quads) in faces.groupBy { it.layer }) {
                val bytes = ByteBufferBuilder(4096).also { storage += it }
                val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, layer.vertexFormat())
                for (quad in quads) for (c in 0..<4) {
                    builder.addVertex(quad.corners[c * 3], quad.corners[c * 3 + 1], quad.corners[c * 3 + 2])
                        .setColor(64, 128, 192, 255).setUv(uvs[c * 2], uvs[c * 2 + 1])
                        .setLight(Emission.packVertexLight(LightCoordsUtil.pack(0, 0), quad.glow)).setNormal(0f, 1f, 0f)
                }
                results.renderedLayers[layer] = builder.buildOrThrow()
            }
            return SectionCapture.capture(
                SectionPos.asLong(0, 0, 0), 0L, region, rain, results, null, ReliefMode.OFF, CaptureScratch(),
            )
        } finally {
            results.release()
            storage.forEach(ByteBufferBuilder::close)
        }
    }

    private fun MeshBucket.flags(record: Int = 0) = TriangleRecord.flags(records, record * TriangleRecord.INTS)
    private fun MeshBucket.thickness() = (flags() and TriangleRecord.THICKNESS_MASK) ushr TriangleRecord.THICKNESS_SHIFT
    private fun MeshBucket.rainReach() = flags() ushr TriangleRecord.RAIN_SHIFT

    @Test
    fun everyLayerKeepsItsShapeColourAndGlow() {
        for (layer in ChunkSectionLayer.entries) {
            val mesh = capture(mapOf(block to Blocks.STONE), Face(layer, top, glow = 7))
            assertEquals(2, mesh.triangleCount)
            for (i in 0..<9) assertEquals(top[i], mesh.vertices[i], 1e-3f)
            assertEquals(0xC08040, TriangleRecord.tint(mesh.records, 0) and 0xFFFFFF)
            assertTrue(TriangleRecord.emission(mesh.records, 0) > 0f)
        }
    }

    @Test
    fun aLightLevelThatNothingShowsStillLightsItsSurroundings() {
        val lamp = captureSection(mapOf(block to Blocks.LIGHT))
        assertEquals(0, lamp.mesh.triangleCount)
        val light = lamp.emitters.lights.single()
        assertEquals(block, light.origin)
        assertEquals(LightOwner(LightOwner.Kind.BLOCK, block.asLong()), light.owner)
        val towards = light.quads.map { Vector3f(it.e1).cross(it.e2) }
        for (axis in 0..2) for (side in listOf(-1f, 1f)) {
            val flux = towards.zip(light.quads) { n, quad -> maxOf(0f, n[axis] * side) * quad.emission }.sum()
            assertEquals(Emission.levelFaceRadiance(15), flux, 1e-4f)
        }
    }

    @Test
    fun lichenGlowsIntoTheRoomAsBrightAsTowardsWhatItGrowsOn() {
        val gap = 0.1f / 16f
        for ((side, height) in listOf(Direction.DOWN to 4f + gap, Direction.UP to 5f - gap)) {
            val lichen = Blocks.GLOW_LICHEN.defaultBlockState().setValue(MultifaceBlock.getFaceProperty(side), true)
            val up = top.copyOf().also { for (c in 0..<4) it[c * 3 + 1] = height }
            val down = FloatArray(12) { up[(3 - it / 3) * 3 + it % 3] }
            val mesh = captureStates(
                mapOf(block to lichen, block.relative(side) to Blocks.STONE.defaultBlockState()),
                arrayOf(Face(ChunkSectionLayer.CUTOUT, up, lichen.lightEmission), Face(ChunkSectionLayer.CUTOUT, down, lichen.lightEmission)),
            ).mesh
            for (record in 0..1) {
                assertEquals(Emission.levelFaceRadiance(lichen.lightEmission), TriangleRecord.emission(mesh.records, record * TriangleRecord.INTS), 1e-3f)
            }
        }
    }

    @Test
    fun aGlowingLayerLiesOnTopOfTheLayerItCovers() {
        val bush = capture(
            mapOf(block to Blocks.FIREFLY_BUSH), Face(ChunkSectionLayer.CUTOUT, top), Face(ChunkSectionLayer.CUTOUT, top, glow = 15),
        )
        val (leaves, fireflies) = (0..1).map { bush.vertices[it * 18 + 1] }
        assertTrue(fireflies > leaves)
        assertTrue(TriangleRecord.emission(bush.records, TriangleRecord.INTS) > 0f)
    }

    @Test
    fun aBlockEntityShowsTheLightOfItsBlockItself() {
        val portal = TheEndPortalBlockEntity(block, Blocks.END_PORTAL.defaultBlockState())
        assertEquals(1, captureSection(mapOf(block to Blocks.END_PORTAL)).emitters.lights.size)
        assertTrue(captureSection(mapOf(block to Blocks.END_PORTAL), drawn = listOf(portal)).emitters.lights.isEmpty())
    }

    @Test
    fun aSeeThroughLightIsBlendedAndGlassStaysGlass() {
        fun layerOf(shown: Block) =
            capture(mapOf(block to shown), Face(ChunkSectionLayer.TRANSLUCENT, top, glow = 11)).flags() and TriangleRecord.LAYER_MASK
        assertEquals(TriangleRecord.LAYER_BLENDED, layerOf(Blocks.NETHER_PORTAL))
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, layerOf(Blocks.STAINED_GLASS.red()))
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, layerOf(Blocks.WATER))
    }

    @Test
    fun onlyPlantsAreThin() {
        val leaf = capture(mapOf(block to Blocks.OAK_LEAVES), Face(ChunkSectionLayer.CUTOUT, top))
        val stone = capture(mapOf(block to Blocks.STONE), Face(ChunkSectionLayer.SOLID, top))
        assertTrue(leaf.flags() and TriangleRecord.FLAG_THIN != 0)
        assertEquals(0, stone.flags() and TriangleRecord.FLAG_THIN)
    }

    @Test
    fun anOverlaySitsInFrontOfTheSolidFaceItCovers() {
        val mesh = capture(
            mapOf(block to Blocks.GRASS_BLOCK), Face(ChunkSectionLayer.SOLID, south), Face(ChunkSectionLayer.CUTOUT, south),
        )
        val solidZ = mesh.vertices[2]
        val overlayZ = mesh.vertices[mesh.opaqueTriCount * 9 + 2]
        assertTrue(overlayZ > solidZ)
        val leaf = capture(mapOf(block to Blocks.OAK_LEAVES), Face(ChunkSectionLayer.CUTOUT, south))
        assertEquals(5f, leaf.vertices[2])
    }

    @Test
    fun rainWetsEveryCornerItReachesAndNoOther() {
        val face = Face(ChunkSectionLayer.SOLID, top)
        val stone = mapOf(block to Blocks.STONE)
        assertEquals(0xFFFF, capture(stone, face, rain = everywhereOpen).rainReach())
        assertEquals(0, capture(stone, face).rainReach())
        val roofedWest = capture(stone, face, rain = rain { x, _ -> if (x < 5) 100 else 0 }).rainReach()
        val (nw, sw, se, ne) = (0..<4).map { roofedWest ushr it * 4 and 15 }
        assertEquals(listOf(0, 0), listOf(nw, sw))
        assertTrue(se in 7..8 && ne in 7..8)
    }

    @Test
    fun waterAgainstGlassIsOneSurface() {
        val blocks = mapOf(block to Blocks.WATER, block.above() to Blocks.STAINED_GLASS.white())
        val lowered = top.copyOf().also { for (c in 0..<4) it[c * 3 + 1] = 4.88f }
        assertEquals(0, capture(blocks, Face(ChunkSectionLayer.TRANSLUCENT, lowered)).triangleCount)
        val glassBottom = floatArrayOf(4f, 5f, 4f, 5f, 5f, 4f, 5f, 5f, 5f, 4f, 5f, 5f)
        val glass = capture(blocks, Face(ChunkSectionLayer.TRANSLUCENT, glassBottom))
        assertTrue(glass.flags() and TriangleRecord.FLAG_SUBMERGED != 0)
        val open = capture(mapOf(block to Blocks.WATER), Face(ChunkSectionLayer.TRANSLUCENT, lowered))
        assertTrue(open.flags() and TriangleRecord.FLAG_WATER != 0)
    }

    @Test
    fun glassKnowsItsDepthAndWhereItMeetsOtherGlass() {
        val red = Blocks.STAINED_GLASS.red()
        val face = Face(ChunkSectionLayer.TRANSLUCENT, top)
        val deep = capture(mapOf(block to red, block.below() to red, block.below(2) to red), face)
        assertEquals(3 + 1, deep.thickness())
        assertEquals(0, deep.flags() and TriangleRecord.FLAG_GLASS_SEAM)
        val seam = capture(mapOf(block to red, block.above() to Blocks.STAINED_GLASS.blue()), face)
        assertTrue(seam.flags() and TriangleRecord.FLAG_GLASS_SEAM != 0)
        val unknown = capture((-1..4).associate { BlockPos(4, it, 4) to red }, face)
        assertEquals(0, unknown.thickness())
        val pane = capture(mapOf(block to Blocks.GLASS_PANE, block.above() to red), face)
        assertEquals(0, pane.triangleCount)
    }

    @Test
    fun aPushedBlockLooksLikeTheSameBlockAtRest() {
        for (kind in listOf(Blocks.SLIME_BLOCK, Blocks.STAINED_GLASS.red(), Blocks.OAK_LEAVES, Blocks.GLOWSTONE)) {
            for (layer in listOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)) {
                if (layer == ChunkSectionLayer.TRANSLUCENT && !TerrainBlockRules.keepsTranslucent(kind.defaultBlockState())) continue
                val glow = kind.defaultBlockState().lightEmission
                val still = capture(mapOf(block to kind), Face(layer, top, glow))
                val state = MovingBlockRenderState().apply { blockPos = block; blockState = kind.defaultBlockState() }
                val target = MeshBucketBuilder().apply { ownerOrdinal = 1 }
                val quads = MovingBlockQuads().apply { begin(state, Matrix4f().translation(4.5f, 4f, 4f), ReliefMode.OFF, target) }.on(layer)
                for (c in 0..<4) quads.addVertex(top[c * 3] - 4f, top[c * 3 + 1] - 4f, top[c * 3 + 2] - 4f)
                    .setColor(ARGB.color(255, 64, 128, 192)).setUv(uvs[c * 2], uvs[c * 2 + 1])
                    .setLight(Emission.packVertexLight(LightCoordsUtil.pack(0, 0), glow)).setNormal(0f, 1f, 0f)
                val moving = target.build()
                val owner = LightOwner(LightOwner.Kind.BLOCK_ENTITY, block.asLong())
                SectionEmitters.collect(block) { add(moving, feature = false) { owner } }
                assertContentEquals(still.records, moving.records)
                assertEquals(still.vertices[0] + 0.5f, moving.vertices[0], 1e-4f)
            }
        }
    }
}

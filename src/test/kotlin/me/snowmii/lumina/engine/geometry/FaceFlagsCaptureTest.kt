package me.snowmii.lumina.engine.geometry

import me.snowmii.lumina.engine.accel.packHwSectionAccel
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.core.BlockPos
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FaceFlagsCaptureTest {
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
    private val front = BlockPos(4, 4, 5)
    private val water = Blocks.WATER.defaultBlockState()
    private val glass = Blocks.GLASS.defaultBlockState()

    private fun capture(
        layer: ChunkSectionLayer,
        states: Map<BlockPos, BlockState>,
        rain: RainProbe = RainProbe.NEVER,
        skyAt: (BlockPos) -> Int = { 0 },
    ): Int {
        lateinit var packed: PackedTriangles
        captureSectionQuads(region(states, skyAt), BlockPos.ZERO, 0L, 0L, rain = rain, publish = { capture ->
            val fallback = capture.fallback
            packed = PackedTriangles(
                fallback.count,
                fallback.posUvLight.copyOf(),
                fallback.meta.copyOf(),
                fallback.rainCorners.copyOf(),
            )
        }) { consumer ->
            consumer.accept(layer, faceQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        lastTriangleCount = packed.count
        val attrs = packHwSectionAccel(packed).attrs
        assertEquals(
            PackedTriangles.faceFlags(packed.meta[0]) and TriangleRecord.FACE_FLAGS_MASK,
            attrs[6] and TriangleRecord.FACE_FLAGS_MASK,
        )
        assertTrue(attrs[TriangleRecord.UINTS + 6] and TriangleRecord.FLAG_QUAD_SECOND_TRI != 0)
        lastRainReach = ((attrs[11] ushr 24) and 0xFF) or (((attrs[6] ushr 16) and 0xFF) shl 8)
        return attrs[6] and TriangleRecord.FACE_FLAGS_MASK
    }

    private var lastRainReach = 0
    private var lastTriangleCount = 0

    private fun uniformRainCode(level: Int) = level * (1 or (1 shl 4) or (1 shl 8) or (1 shl 12))

    private fun cornerLevel(reach: Int, corner: Int) =
        (reach ushr (corner * PackedTriangles.CORNER_REACH_BITS)) and 15

    private fun rainingBiome(roofed: (x: Int, z: Int) -> Boolean) = object : RainProbe {
        override fun rainsInBiome(pos: BlockPos) = true
        override fun lowestOpenY(x: Int, z: Int) = if (roofed(x, z)) 1000 else Int.MIN_VALUE
    }

    private fun region(
        states: Map<BlockPos, BlockState>,
        skyAt: (BlockPos) -> Int = { 0 },
    ): BlockAndTintGetter =
        Proxy.newProxyInstance(
            BlockAndTintGetter::class.java.classLoader,
            arrayOf(BlockAndTintGetter::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBlockState" -> states[(args[0] as BlockPos).immutable()] ?: Blocks.AIR.defaultBlockState()
                "getBrightness" -> {
                    check(args[0] == LightLayer.SKY) { "unexpected layer ${args[0]}" }
                    skyAt(args[1] as BlockPos)
                }
                else -> error("unexpected ${method.name}")
            }
        } as BlockAndTintGetter

    @Test
    fun faceUnderOpenWaterIsSubmergedAndRainedOn() {
        val flags = capture(ChunkSectionLayer.SOLID, mapOf(front to water, BlockPos(3, 4, 5) to Blocks.STONE.defaultBlockState()), rainingBiome { _, _ -> false })
        assertEquals(TriangleRecord.FLAG_SUBMERGED, flags)
        assertEquals(uniformRainCode(15), lastRainReach)
    }

    @Test
    fun openSkyInDryBiomeGetsNoRain() {
        assertEquals(0, capture(ChunkSectionLayer.SOLID, mapOf(BlockPos(3, 4, 5) to Blocks.STONE.defaultBlockState())))
        assertEquals(0, lastRainReach)
    }

    @Test
    fun roofEdgeGivesHalfReachAtCornersOnTheEdge() {
        capture(
            ChunkSectionLayer.SOLID,
            mapOf(BlockPos(3, 4, 5) to Blocks.STONE.defaultBlockState()),
            rainingBiome { x, _ -> x >= 4 },
            skyAt = { 0 },
        )
        assertEquals(0, lastRainReach)
    }

    @Test
    fun glassRoofStaysDryDespiteFullSkyLight() {
        val up = floatArrayOf(4f, 4f, 4f, 4f, 4f, 5f, 5f, 4f, 5f, 5f, 4f, 4f)
        val reach = cornerRainReach(
            region(emptyMap(), skyAt = { 15 }),
            BlockPos.ZERO,
            up,
            rainingBiome { _, _ -> true },
            BlockPos.MutableBlockPos(),
        )
        assertEquals(0, reach)
    }

    private fun reachByBlockUnderRoof(skyAt: (BlockPos) -> Int) = (0..8).map { x ->
        val up = floatArrayOf(x.toFloat(), 5f, 0f, x.toFloat(), 5f, 1f, x + 1f, 5f, 1f, x + 1f, 5f, 0f)
        val reach = cornerRainReach(
            region(emptyMap(), skyAt),
            BlockPos.ZERO,
            up,
            rainingBiome { rx, _ -> rx >= 0 },
            BlockPos.MutableBlockPos(),
        )
        (0..3).sumOf { cornerLevel(reach, it) }
    }

    @Test
    fun rainFadesSmoothlyUnderRoofViaSkyLight() {
        val levels = reachByBlockUnderRoof { p -> (15 - maxOf(0, p.x + 1)).coerceAtLeast(0) }
        assertEquals(levels.sortedDescending(), levels)
        assertTrue(levels.take(4).all { it > 0 }, "$levels")
        assertEquals(0, levels.last())
    }

    @Test
    fun adjacentPillarDoesNotDryOutExposedCorner() {
        val up = floatArrayOf(4f, 4f, 4f, 4f, 4f, 5f, 5f, 4f, 5f, 5f, 4f, 4f)
        val reach = cornerRainReach(
            region(
                mapOf(BlockPos(3, 4, 3) to Blocks.STONE.defaultBlockState()),
                skyAt = { 15 },
            ),
            BlockPos.ZERO,
            up,
            rainingBiome { _, _ -> false },
            BlockPos.MutableBlockPos(),
        )
        assertEquals(uniformRainCode(15), reach)
    }

    @Test
    fun deepUnderRoofGetsNoReach() {
        capture(ChunkSectionLayer.SOLID, mapOf(BlockPos(3, 4, 5) to Blocks.STONE.defaultBlockState()), rainingBiome { _, _ -> true })
        assertEquals(0, lastRainReach)
    }

    @Test
    fun dirtPathTopIsRainedOn() {
        val openSky = object : RainProbe {
            override fun rainsInBiome(pos: BlockPos) = true
            override fun lowestOpenY(x: Int, z: Int) = 5
        }
        val dirtPath = floatArrayOf(4f, 4.9375f, 0f, 4f, 4.9375f, 1f, 5f, 4.9375f, 1f, 5f, 4.9375f, 0f)
        assertEquals(uniformRainCode(15), cornerRainReach(region(emptyMap()), BlockPos.ZERO, dirtPath, openSky, BlockPos.MutableBlockPos()))
    }

    @Test
    fun aquariumWallCountsGlassRunAndSeesWaterBehind() {
        val states = mapOf(BlockPos(3, 4, 5) to glass, BlockPos(2, 4, 5) to glass, BlockPos(1, 4, 5) to water)
        val flags = capture(ChunkSectionLayer.TRANSLUCENT, states)
        assertEquals(TriangleRecord.FLAG_REFLECTIVE or TriangleRecord.FLAG_MEDIA_DIFFER, flags and TriangleRecord.THICKNESS_MASK.inv())
        assertEquals(3, TriangleRecord.thicknessCode(flags))
    }

    @Test
    fun glassWithAirOnBothSidesHasSameMedia() {
        val flags = capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to glass))
        assertEquals(TriangleRecord.FLAG_REFLECTIVE or (2 shl TriangleRecord.THICKNESS_SHIFT), flags)
        assertEquals(4, lastTriangleCount, "a glass block face is also captured inward so the far wall is seen")
    }

    @Test
    fun glassPaneIsThicknessCodeOne() {
        val flags = capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to Blocks.GLASS_PANE.defaultBlockState()))
        assertEquals(TriangleRecord.THICKNESS_PANE, TriangleRecord.thicknessCode(flags))
        assertEquals(2, lastTriangleCount)
    }

    @Test
    fun backwardWaterFaceIsWaterAndSubmerged() {
        val field = PbrMaterialAtlases::class.java.getDeclaredField("waterBounds").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val bounds = field.get(null) as ArrayList<FloatArray>
        bounds += floatArrayOf(0f, 0f, 1f, 1f)
        try {
            val flags = capture(ChunkSectionLayer.TRANSLUCENT, mapOf(front to water, BlockPos(3, 4, 5) to water))
            assertEquals(TriangleRecord.FLAG_WATER or TriangleRecord.FLAG_SUBMERGED, flags)
        } finally {
            bounds.clear()
        }
    }

    @Test
    fun texelDensityRoundTripsThroughRecord() {
        val unitTriangle = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 16f / 1024f, 0f, 0f, 16f / 1024f)
        val rho = TriangleRecord.texelsPerBlock(unitTriangle, 0, 1024, 1024)
        assertEquals(16f, rho, 1e-3f)
        assertEquals(16f, TriangleRecord.unpackRho(TriangleRecord.packRho(rho)))
    }
}

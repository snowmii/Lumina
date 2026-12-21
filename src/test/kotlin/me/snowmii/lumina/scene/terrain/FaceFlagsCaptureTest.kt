package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.materials.ATLAS_EMISSION_LIT
import me.snowmii.lumina.materials.ATLAS_EMISSION_MASKED
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissionTexels
import me.snowmii.lumina.materials.glowTexel
import me.snowmii.lumina.scene.MeshBucket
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
        private const val OPAQUE_WHITE = -0x1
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
        var flags = 0
        lastTriangleCount = 0
        captureSectionQuads(region(states, skyAt), BlockPos.ZERO, publish = { mesh ->
            lastTriangleCount = mesh.triangleCount
            if (mesh.isEmpty) return@captureSectionQuads
            flags = mesh.flags(0)
            assertTrue(mesh.flags(1) and TriangleRecord.FLAG_QUAD_SECOND_TRI != 0)
        }, rain = rain) { consumer ->
            consumer.accept(layer, faceQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        lastRainReach = flags ushr Short.SIZE_BITS
        return flags and TriangleRecord.FACE_FLAGS_MASK
    }

    private var lastRainReach = 0
    private var lastTriangleCount = 0

    private fun uniformRainCode(level: Int) = level * (1 or (1 shl 4) or (1 shl 8) or (1 shl 12))

    private fun cornerLevel(reach: Int, corner: Int) =
        (reach ushr (corner * MeshBucket.CORNER_REACH_BITS)) and 15

    private fun rainingBiome(roofed: (x: Int, z: Int) -> Boolean) = object : RainProbe {
        override fun rainsInBiome(pos: BlockPos) = true
        override fun lowestOpenY(x: Int, z: Int) = if (roofed(x, z)) 1000 else Int.MIN_VALUE
    }

    private fun region(
        states: Map<BlockPos, BlockState>,
        skyAt: (BlockPos) -> Int = { 0 },
        blockAt: (BlockPos) -> Int = { 0 },
    ): BlockAndTintGetter =
        Proxy.newProxyInstance(
            BlockAndTintGetter::class.java.classLoader,
            arrayOf(BlockAndTintGetter::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBlockState" -> states[(args[0] as BlockPos).immutable()] ?: Blocks.AIR.defaultBlockState()
                "getBrightness" -> when (args[0]) {
                    LightLayer.SKY -> skyAt(args[1] as BlockPos)
                    LightLayer.BLOCK -> blockAt(args[1] as BlockPos)
                    else -> error("unexpected layer ${args[0]}")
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
    fun aquariumWallCountsGlassRunThickness() {
        val states = mapOf(BlockPos(3, 4, 5) to glass, BlockPos(2, 4, 5) to glass, BlockPos(1, 4, 5) to water)
        val flags = capture(ChunkSectionLayer.TRANSLUCENT, states)
        assertEquals(0, flags and TriangleRecord.THICKNESS_MASK.inv())
        val single = capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to glass))
        fun thickness(f: Int) = (f and TriangleRecord.THICKNESS_MASK) ushr TriangleRecord.THICKNESS_SHIFT
        assertTrue(thickness(flags) > thickness(single))
    }

    @Test
    fun glassWithAirOnBothSidesStaysCleanOfSeamFlags() {
        val flags = capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to glass))
        assertEquals(0, flags and TriangleRecord.THICKNESS_MASK.inv())
        assertEquals(2, lastTriangleCount)
    }

    @Test
    fun glassPaneIsThicknessCodeOne() {
        val flags = capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to Blocks.GLASS_PANE.defaultBlockState()))
        assertEquals(TriangleRecord.THICKNESS_PANE, (flags and TriangleRecord.THICKNESS_MASK) ushr TriangleRecord.THICKNESS_SHIFT)
        assertEquals(2, lastTriangleCount)
    }

    @Test
    fun copperGrateIsNotAGlassSeamAndDoesNotCullGlassPane() {
        val grate = Blocks.COPPER_GRATE.weathering().unaffected().defaultBlockState()
        val redGlass = Blocks.STAINED_GLASS.red().defaultBlockState()
        val seamFlags = capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to redGlass, BlockPos(4, 4, 5) to grate))
        assertEquals(0, seamFlags and TriangleRecord.FLAG_GLASS_SEAM)

        capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to Blocks.GLASS_PANE.defaultBlockState(), BlockPos(4, 4, 5) to grate))
        assertEquals(2, lastTriangleCount)
    }

    @Test
    fun differentlyColoredGlassPanesKeepTheirSeamAndSameIceBlocksCullIt() {
        val redPane = Blocks.STAINED_GLASS_PANE.red().defaultBlockState()
        val bluePane = Blocks.STAINED_GLASS_PANE.blue().defaultBlockState()
        capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to redPane, BlockPos(4, 4, 5) to bluePane))
        assertEquals(2, lastTriangleCount)

        val ice = Blocks.ICE.defaultBlockState()
        capture(ChunkSectionLayer.TRANSLUCENT, mapOf(BlockPos(3, 4, 5) to ice, BlockPos(4, 4, 5) to ice))
        assertEquals(0, lastTriangleCount)
    }

    @Test
    fun wallAndGroundGlowLichenCollapseToRoomFacingQuadWithMatchingEmission() {
        val lichen = Blocks.GLOW_LICHEN.defaultBlockState()
        val stone = Blocks.STONE.defaultBlockState()
        val inset = 0.1f / 16f
        val frontUvs = floatArrayOf(0.2f, 0.2f, 0.2f, 0.4f, 0.4f, 0.4f, 0.4f, 0.2f)
        val rotatedBackUvs = floatArrayOf(0.4f, 0.4f, 0.4f, 0.2f, 0.2f, 0.2f, 0.2f, 0.4f)

        val wallNorthIntoStone = floatArrayOf(
            4f, 5f, 5f + inset,
            4f, 4f, 5f + inset,
            3f, 4f, 5f + inset,
            3f, 5f, 5f + inset,
        )
        val wallSouthIntoRoom = floatArrayOf(
            3f, 5f, 5f + inset,
            3f, 4f, 5f + inset,
            4f, 4f, 5f + inset,
            4f, 5f, 5f + inset,
        )
        val groundDownIntoFloor = floatArrayOf(
            3f, 4f + inset, 6f,
            3f, 4f + inset, 5f,
            4f, 4f + inset, 5f,
            4f, 4f + inset, 6f,
        )
        val groundUpIntoRoom = floatArrayOf(
            3f, 4f + inset, 5f,
            3f, 4f + inset, 6f,
            4f, 4f + inset, 6f,
            4f, 4f + inset, 5f,
        )

        lateinit var wallMesh: MeshBucket
        captureSectionQuads(
            region(mapOf(BlockPos(3, 4, 5) to lichen, BlockPos(3, 4, 4) to stone)),
            BlockPos.ZERO,
            publish = { wallMesh = it },
        ) { consumer ->
            consumer.accept(ChunkSectionLayer.CUTOUT, wallNorthIntoStone.copyOf(), rotatedBackUvs.copyOf(), FloatArray(12) { 1f }, 7)
            consumer.accept(ChunkSectionLayer.CUTOUT, wallSouthIntoRoom.copyOf(), frontUvs.copyOf(), FloatArray(12) { 1f }, 7)
        }

        lateinit var groundMesh: MeshBucket
        captureSectionQuads(
            region(mapOf(BlockPos(3, 4, 5) to lichen, BlockPos(3, 3, 5) to stone)),
            BlockPos.ZERO,
            publish = { groundMesh = it },
        ) { consumer ->
            consumer.accept(ChunkSectionLayer.CUTOUT, groundDownIntoFloor.copyOf(), rotatedBackUvs.copyOf(), FloatArray(12) { 1f }, 7)
            consumer.accept(ChunkSectionLayer.CUTOUT, groundUpIntoRoom.copyOf(), frontUvs.copyOf(), FloatArray(12) { 1f }, 7)
        }

        assertEquals(2, wallMesh.triangleCount)
        assertEquals(2, groundMesh.triangleCount)
        assertEquals(
            TriangleRecord.emission(wallMesh.records, wallMesh.recordOffset(0)),
            TriangleRecord.emission(groundMesh.records, groundMesh.recordOffset(0)),
        )
        assertEquals(frontUvs[0], TriangleRecord.u(groundMesh.packedUv(0, 0)), 1e-4f)
        assertEquals(frontUvs[1], TriangleRecord.v(groundMesh.packedUv(0, 0)), 1e-4f)

        val wallNormal = FloatArray(3)
        val groundNormal = FloatArray(3)
        TriangleRecord.geometricNormal(
            wallMesh.vertices[0], wallMesh.vertices[1], wallMesh.vertices[2],
            wallMesh.vertices[3], wallMesh.vertices[4], wallMesh.vertices[5],
            wallMesh.vertices[6], wallMesh.vertices[7], wallMesh.vertices[8],
            wallNormal,
        )
        TriangleRecord.geometricNormal(
            groundMesh.vertices[0], groundMesh.vertices[1], groundMesh.vertices[2],
            groundMesh.vertices[3], groundMesh.vertices[4], groundMesh.vertices[5],
            groundMesh.vertices[6], groundMesh.vertices[7], groundMesh.vertices[8],
            groundNormal,
        )
        assertTrue(wallNormal[2] > 0f, "wall glow lichen normal should face into the room (+Z)")
        assertTrue(groundNormal[1] > 0f, "ground glow lichen normal should face upward (+Y)")
    }

    @Test
    fun shallowWaterDropsBackwardUndersideAndInwardSideQuads() {
        val sand = Blocks.SAND.defaultBlockState()
        val waterPos = BlockPos(4, 4, 4)
        val states = mapOf(waterPos to water, BlockPos(4, 3, 4) to sand)
        val topY = 4f + 8f / 9f
        val upwardTop = floatArrayOf(
            4f, topY, 4f,
            4f, topY, 5f,
            5f, topY, 5f,
            5f, topY, 4f,
        )
        val backwardUnderside = floatArrayOf(
            4f, topY, 4f,
            5f, topY, 4f,
            5f, topY, 5f,
            4f, topY, 5f,
        )
        val outwardSide = floatArrayOf(
            4f, 4f, 5f,
            4f, topY, 5f,
            4f, topY, 4f,
            4f, 4f, 4f,
        )
        val inwardInsetSide = floatArrayOf(
            4.001f, 4f, 4f,
            4.001f, topY, 4f,
            4.001f, topY, 5f,
            4.001f, 4f, 5f,
        )
        val floatingBottom = floatArrayOf(
            4f, 4f, 4f,
            5f, 4f, 4f,
            5f, 4f, 5f,
            4f, 4f, 5f,
        )

        lateinit var shallowMesh: MeshBucket
        captureSectionQuads(
            region(states),
            BlockPos.ZERO,
            publish = { shallowMesh = it },
        ) { consumer ->
            consumer.accept(ChunkSectionLayer.TRANSLUCENT, upwardTop.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
            consumer.accept(ChunkSectionLayer.TRANSLUCENT, backwardUnderside.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
            consumer.accept(ChunkSectionLayer.TRANSLUCENT, outwardSide.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
            consumer.accept(ChunkSectionLayer.TRANSLUCENT, inwardInsetSide.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        assertEquals(4, shallowMesh.triangleCount, "only outward top and outward side quads should remain")
        for (tri in 0..<shallowMesh.triangleCount) {
            assertEquals(TriangleRecord.FLAG_WATER, shallowMesh.flags(tri) and (TriangleRecord.FLAG_WATER or TriangleRecord.FLAG_SUBMERGED))
        }

        lateinit var floatingMesh: MeshBucket
        captureSectionQuads(
            region(mapOf(waterPos to water)),
            BlockPos.ZERO,
            publish = { floatingMesh = it },
        ) { consumer ->
            consumer.accept(ChunkSectionLayer.TRANSLUCENT, floatingBottom.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        assertEquals(2, floatingMesh.triangleCount, "boundary bottom face of floating water facing air must be kept")
    }

    @Test
    fun waterloggedCutoutKeepsSolidLayerSeparateFromWaterFluidFace() {
        val kelp = Blocks.KELP.defaultBlockState()
        val states = mapOf(BlockPos(4, 4, 4) to kelp)
        val topY = 4f + 8f / 9f
        val upwardTop = floatArrayOf(
            4f, topY, 4f,
            4f, topY, 5f,
            5f, topY, 5f,
            5f, topY, 4f,
        )
        val cutoutLeaf = floatArrayOf(
            4.5f, 4f, 4f,
            4.5f, 5f, 4f,
            4.5f, 5f, 5f,
            4.5f, 4f, 5f,
        )
        lateinit var mesh: MeshBucket
        captureSectionQuads(
            region(states),
            BlockPos.ZERO,
            publish = { mesh = it },
        ) { consumer ->
            consumer.accept(ChunkSectionLayer.TRANSLUCENT, upwardTop.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
            consumer.accept(ChunkSectionLayer.CUTOUT, cutoutLeaf.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 0)
        }
        assertTrue(mesh.triangleCount >= 4, "expected water quad and cutout quad")
        assertEquals(TriangleRecord.FLAG_WATER, mesh.flags(0) and TriangleRecord.FLAG_WATER)
        assertEquals(TriangleRecord.FLAG_WATER, mesh.flags(1) and TriangleRecord.FLAG_WATER)
        for (tri in 2 until mesh.triangleCount) {
            assertEquals(0, mesh.flags(tri) and TriangleRecord.FLAG_WATER, "cutout face of waterlogged block must not be FLAG_WATER")
        }
    }

    @Test
    fun duplicatedEmitterQuadDoesNotAddLight() {
        val partialQuad = floatArrayOf(
            3.25f, 4.25f, 5.25f,
            3.25f, 4.75f, 5.25f,
            3.75f, 4.75f, 5.25f,
            3.75f, 4.25f, 5.25f,
        )
        fun captureEmission(copies: Int): Float {
            var emission = 0f
            captureSectionQuads(region(emptyMap()), BlockPos.ZERO, publish = { mesh ->
                assertEquals(2, mesh.triangleCount)
                emission = TriangleRecord.emission(mesh.records, mesh.recordOffset(0))
            }) { consumer ->
                repeat(copies) {
                    consumer.accept(ChunkSectionLayer.SOLID, partialQuad.copyOf(), faceUvs.copyOf(), FloatArray(12) { 1f }, 15)
                }
            }
            return emission
        }
        val single: Float
        val duplicated: Float
        Emission.setAtlas(EmissionTexels(1, 1).apply {
            emission[0, 0] = ATLAS_EMISSION_MASKED or ATLAS_EMISSION_LIT
            glow[0, 0] = glowTexel(OPAQUE_WHITE, 1f)
        })
        try {
            single = captureEmission(1)
            duplicated = captureEmission(2)
        } finally {
            Emission.clearAtlas()
        }
        assertEquals(Emission.FULL_LEVEL_FACE_RADIANCE, single, Emission.FULL_LEVEL_FACE_RADIANCE * 1e-3f)
        assertEquals(single, duplicated)
    }

    @Test
    fun capturesSkyAndBlockLightIntoTintTopByte() {
        val colors = floatArrayOf(
            0.5f, 0.25f, 1.0f,
            0.5f, 0.25f, 1.0f,
            0.5f, 0.25f, 1.0f,
            0.5f, 0.25f, 1.0f,
        )
        var tintWord = 0
        captureSectionQuads(
            region(emptyMap(), skyAt = { 3 }, blockAt = { 14 }),
            BlockPos.ZERO,
            publish = { mesh ->
                tintWord = TriangleRecord.tint(mesh.records, mesh.recordOffset(0))
            },
        ) { consumer ->
            consumer.accept(ChunkSectionLayer.SOLID, faceQuad.copyOf(), faceUvs.copyOf(), colors, 0)
        }
        assertEquals(TriangleRecord.packLightLevel(3, 14), (tintWord ushr 24) and 0xFF)
        assertEquals(128, tintWord and 0xFF)
        assertEquals(64, (tintWord ushr 8) and 0xFF)
        assertEquals(255, (tintWord ushr 16) and 0xFF)
    }
}

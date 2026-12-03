package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.packHwSectionAccel
import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.FeatureMaterial
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlatLightCatalogTest {
    private val section = SectionPos.asLong(-2, 0, 3)
    private val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
    private val colors = FloatArray(12) { 1f }

    private fun PackedTrianglesBuilder.face(x: Int, y: Float = 1f, z: Int = 0) {
        val a = x.toFloat()
        val c = z.toFloat()
        appendQuad(floatArrayOf(a, y, c, a, y, c + 1f, a + 1f, y, c + 1f, a + 1f, y, c),
            uv, colors, opaque = true, translucent = false, emissionLevel = 2f, cellIndex = 0,
            cutout = false, thin = false, faceFlags = 0, cornerRainReach = 0)
    }

    @Test
    fun adjacentFacesTileButClustersStopAtFourBlocks() {
        val builder = PackedTrianglesBuilder()
        for (x in 0..CLUSTER_SIDE) builder.face(x)
        val accel = packHwSectionAccel(builder.borrowHw())
        val lights = SectionLights.collect(section, accel)
        val origin = SectionPos.of(section).origin()
        assertEquals(listOf(origin, origin.offset(CLUSTER_SIDE, 0, 0)), lights.lights.map { it.origin })
        val tile = lights.lights.first().classes.flatten().single()
        assertEquals(CLUSTER_SIDE, tile.width * tile.height)
        assertEquals(PLANE_STEPS_PER_BLOCK, lights.lights.first().planes[2])

        val arena = StaticLightArena()
        val base = arena.replace(section, lights)
        for (triangle in 0 until accel.triangleCount) {
            val record = accel.recordOffset(triangle)
            val ordinal = TriangleRecord.emitterOrdinal(accel.attrs, record)
            val expected = if (triangle < CLUSTER_SIDE * 2) base else base + 1
            assertEquals(expected, base + ordinal - 1)
            assertEquals(2f, TriangleRecord.emission(accel.attrs, record))
        }
    }

    @Test
    fun faceClassOverflowAndOutOfRangePlanesStaySampleable() {
        val builder = PackedTrianglesBuilder()
        val faceCount = UByte.MAX_VALUE.toInt() + 1
        repeat(faceCount) { i -> builder.face(0, 0.25f + i * (0.5f / faceCount)) }
        val accel = packHwSectionAccel(builder.borrowHw())
        val lights = SectionLights.collect(section, accel).lights
        val first = lights.single()
        assertEquals(SectionPos.of(section).origin(), first.origin)
        assertEquals(UByte.MAX_VALUE.toInt(), first.classes[2].size)
        assertEquals(1, first.classes[OTHER_CLASS].size)

        val second = PackedTrianglesBuilder().apply {
            for (y in 1..CLUSTER_SIDE) face(0, y.toFloat())
            face(0, CLUSTER_SIDE + 0.5f * HALF_BLOCK_STEP)
        }
        val stacked = SectionLights.collect(section, packHwSectionAccel(second.borrowHw())).lights.single()
        assertEquals(CLUSTER_SIDE, stacked.classes[2].size)
        assertEquals(PLANE_STEPS_PER_BLOCK, stacked.planes[2])
        assertEquals(1, stacked.classes[OTHER_CLASS].size)
    }

    @Test
    fun sectionBlocksReuseTheirSlotsWithNewGenerations() {
        val arena = StaticLightArena()
        val builder = PackedTrianglesBuilder().apply {
            for (x in 0..2) face(2 * x)
        }
        val three = SectionLights.collect(section, packHwSectionAccel(builder.borrowHw()))
        val base = arena.replace(section, three)
        val nextKey = section + 1
        val one = SectionLights(listOf(three.lights.first()))
        val next = arena.replace(nextKey, one)
        assertEquals(FIRST_STATIC_LIGHT, base)
        assertEquals(base + 4, next)
        assertEquals(0, arena.slots.generation(base))

        arena.replace(section, SectionLights.EMPTY)
        assertContentEquals(intArrayOf(next), arena.slots.active.toIntArray())
        assertEquals(base, arena.replace(section, three))
        assertEquals(1, arena.slots.generation(base))
        assertEquals(0, arena.slots.generation(next))
        assertContentEquals(intArrayOf(next, base, base + 1, base + 2), arena.slots.active.toIntArray())
    }

    @Test
    fun greedyTilingMergesSheetsRegardlessOfOrderAndPreservesLShapes() {
        val sheet = PackedTrianglesBuilder().apply {
            face(2, 1f, 2)
            for (z in CLUSTER_SIDE - 1 downTo 0) for (x in CLUSTER_SIDE - 1 downTo 0) {
                if (x != 2 || z != 2) face(x, 1f, z)
            }
        }
        val tiled = SectionLights.collect(section, packHwSectionAccel(sheet.borrowHw())).lights.single()
        val tile = tiled.classes.flatten().single()
        assertEquals(CLUSTER_SIDE, tile.width)
        assertEquals(CLUSTER_SIDE, tile.height)

        val lShape = PackedTrianglesBuilder().apply {
            face(1, 1f, 1)
            face(0, 1f, 0)
            face(1, 1f, 0)
        }
        val lTiles = SectionLights.collect(section, packHwSectionAccel(lShape.borrowHw())).lights.single().classes.flatten()
        assertEquals(3, lTiles.sumOf { it.width * it.height })
    }

    @Test
    fun dynamicEmittersSkipZeroScaleParticlesAndKeepViewerIdStable() {
        val emitters = DynamicEmitters()
        val sink = DirectFeatureSink()
        val world = DirectFeatureStream()
        val viewer = DirectFeatureStream()
        val poses = GpuPoseStream()
        val atlasSize = TracerTextureArray.packSize(16, 16)

        fun emitQuad(stream: DirectFeatureStream, x: Float, z: Float) {
            sink.beginOwner(stream, 0, 0, 0)
            val v = sink.select(FeatureMaterial(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, cutout = false), emissionLevel = 1f)
            v.addVertex(x, 1f, z).setUv(0f, 0f)
            v.addVertex(x, 1f, z + 1f).setUv(0f, 1f)
            v.addVertex(x + 1f, 1f, z + 1f).setUv(1f, 1f)
            v.addVertex(x + 1f, 1f, z).setUv(1f, 0f)
            sink.endOwner()
        }

        world.begin(0L); viewer.begin(0L); poses.clear()
        emitQuad(world, 0f, 0f)
        val stationary = DynamicEmitters.StationaryMark.of(world, poses)
        emitQuad(world, 0f, 0f)
        emitQuad(viewer, 0f, 0f)
        poses.particles.add(2f, 2f, 2f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f,
            TriangleRecord.featureMaterialBits(1, TerrainLayout.PARTICLE_FLAG), -1, 1f)
        emitters.capture(world, viewer, poses, stationary, 0L) { atlasSize }
        emitters.finish()

        assertEquals(3, emitters.lights.size)
        val stationaryLight = emitters.lights.single { it.flags == 0 }
        val movingLights = emitters.lights.filter { it.flags == LIGHT_FLAG_DYNAMIC_MOVING }
        assertEquals(2, movingLights.size)
        val viewerLight = movingLights.last()
        assertTrue(emitters.lights.all { it.surface.quadCount > 0 })
        assertEquals(0, poses.particles.lightIds[0])

        world.begin(0L); viewer.begin(0L); poses.clear()
        emitQuad(viewer, 5f, 3f)
        emitters.capture(world, viewer, poses, DynamicEmitters.StationaryMark.ZERO, 0L) { atlasSize }
        emitters.finish()

        val movedViewer = emitters.lights.single()
        assertEquals(viewerLight.id, movedViewer.id)
        assertEquals(viewerLight.generation, movedViewer.generation)
        assertEquals(LIGHT_FLAG_DYNAMIC_MOVING, movedViewer.flags)
        assertTrue(stationaryLight.id != movedViewer.id)
    }

    @Test
    fun spritePixelPoolDeduplicatesAndRebakesNonBlockAtlasOnlyOnInvalidation() {
        val pool = SpritePixelTablePool()
        val size = TracerTextureArray.packSize(16, 16)
        val blockSprite = SpritePixels(EmissiveQuads.TERRAIN_TEX, size, 0, 0, 16, 16, -1, 1f, false)
        val particleSprite = SpritePixels(3 or EmissiveQuads.PARTICLE_TEX, size, 0, 0, 8, 8, -1, 1f, true)

        val b1 = pool.retain(blockSprite)
        val p1 = pool.retain(particleSprite)
        val p2 = pool.retain(particleSprite)
        assertEquals(p1.block, p2.block)
        assertEquals(2, pool.drainBakes(tick = false).size)

        pool.release(p1)
        assertEquals(0, pool.drainBakes(tick = false).size)

        pool.rebakeNonBlockAtlas()
        val rebaked = pool.drainBakes(tick = false)
        assertEquals(listOf(p2), rebaked)

        pool.release(b1)
        pool.release(p2)
    }

    private companion object {
        const val HALF_BLOCK_STEP = 1f / PLANE_STEPS_PER_BLOCK
    }
}

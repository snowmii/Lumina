package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.features.DirectFeatureSink
import me.snowmii.lumina.engine.accel.features.DirectFeatureStream
import me.snowmii.lumina.engine.accel.features.FeatureMaterial
import me.snowmii.lumina.engine.accel.features.GpuPoseStream
import me.snowmii.lumina.engine.accel.terrain.PackedTrianglesBuilder
import me.snowmii.lumina.engine.accel.terrain.cornerRainReach
import me.snowmii.lumina.engine.accel.terrain.packHwSectionAccel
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

    private fun arena() = StaticLightArena(LightSlots(FIRST_STATIC_LIGHT, LIGHT_ID_LIMIT))

    @Test
    fun eachGlowingBlockIsOneLightItsTrianglesPointAt() {
        val builder = PackedTrianglesBuilder()
        for (x in 0..2) builder.face(x)
        builder.face(0, 0.5f)
        val accel = packHwSectionAccel(builder.borrowHw())
        val lights = SectionLights.collect(section, accel)
        val origin = SectionPos.of(section).origin()
        assertEquals((0..2).map { origin.offset(it, 0, 0) }, lights.lights.map { it.origin })
        assertEquals(listOf(2, 1, 1), lights.lights.map { it.quadCount })

        val base = arena().replace(section, lights)
        val expected = listOf(0, 0, 1, 1, 2, 2, 0, 0)
        for (triangle in 0 until accel.triangleCount) {
            val ordinal = TriangleRecord.emitterOrdinal(accel.attrs, accel.recordOffset(triangle))
            assertEquals(base + expected[triangle], base + ordinal - 1)
        }
    }

    @Test
    fun arenasSharingSlotsNeverHandOutTheSameId() {
        val slots = LightSlots(FIRST_STATIC_LIGHT, LIGHT_ID_LIMIT)
        val terrain = StaticLightArena(slots)
        val features = StaticLightArena(slots)
        val lights = SectionLights.collect(section, packHwSectionAccel(PackedTrianglesBuilder().apply { face(0) }.borrowHw()))
        val a = terrain.replace(section, lights)
        val b = features.replace(section, lights)
        assertTrue(a != b)
        assertContentEquals(intArrayOf(a, b), slots.active.toIntArray())
    }

    @Test
    fun removedLightsAreReleasedUntilTheirIdIsReused() {
        val arena = arena()
        val lights = SectionLights.collect(section, packHwSectionAccel(PackedTrianglesBuilder().apply { face(0) }.borrowHw()))
        val id = arena.replace(section, lights)
        arena.replace(section, SectionLights.EMPTY)
        assertContentEquals(intArrayOf(id), arena.slots.drainReleased())
        assertContentEquals(intArrayOf(), arena.slots.drainReleased())

        arena.replace(section, lights)
        arena.replace(section, SectionLights.EMPTY)
        assertEquals(id, arena.replace(section + 1, lights))
        assertContentEquals(intArrayOf(), arena.slots.drainReleased())
    }

    @Test
    fun sectionBlocksReuseTheirSlotsWithNewGenerations() {
        val arena = arena()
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
    fun sectionRebuildKeepsSurvivingBlockIdsAndGenerationsStable() {
        val arena = arena()
        val initialAccel = packHwSectionAccel(PackedTrianglesBuilder().apply {
            face(0); face(2); face(4)
        }.borrowHw())
        val initial = SectionLights.collect(section, initialAccel)
        val base = arena.replace(section, initial)
        val initialIds = initial.lights.indices.map { base + it }

        val editedAccel = packHwSectionAccel(PackedTrianglesBuilder().apply {
            face(4); face(6)
        }.borrowHw())
        val edited = SectionLights.collect(section, editedAccel)
        val ordinals = arena.planOrdinals(section, edited)
        assertTrue(ordinals != null)
        remapEmitterOrdinals(editedAccel.attrs, editedAccel.attrs.size / TriangleRecord.UINTS, ordinals)
        val rebuiltBase = arena.replace(section, edited)

        assertEquals(base, rebuiltBase)
        val survivingSlot = arena.sections[section]!!.slotsByIndex[0]
        val addedSlot = arena.sections[section]!!.slotsByIndex[1]
        assertEquals(initialIds[2], rebuiltBase + survivingSlot)
        assertEquals(0, arena.slots.generation(rebuiltBase + survivingSlot))
        assertTrue(addedSlot != survivingSlot)
        assertEquals(1, arena.slots.generation(rebuiltBase + addedSlot))
        assertEquals(survivingSlot + 1, TriangleRecord.emitterOrdinal(editedAccel.attrs, editedAccel.recordOffset(0)))
        assertEquals(addedSlot + 1, TriangleRecord.emitterOrdinal(editedAccel.attrs, editedAccel.recordOffset(2)))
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
}

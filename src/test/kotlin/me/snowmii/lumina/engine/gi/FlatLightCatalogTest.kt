package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.features.DirectFeatureSink
import me.snowmii.lumina.engine.accel.features.DirectFeatureStream
import me.snowmii.lumina.engine.accel.features.FeatureMaterial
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

    private fun arena(ids: StaticLightIds = StaticLightIds()) = StaticLightArena(ids)

    private fun StaticLightArena.lightIds(key: Long = section) = sections[key]!!.lightIds.toList()

    private fun lightsAt(vararg xs: Int) =
        SectionLights.collect(section, packHwSectionAccel(PackedTrianglesBuilder().apply { xs.forEach { face(it) } }.borrowHw()))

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

        arena().replace(section, lights)
        val expected = listOf(0, 0, 1, 1, 2, 2, 0, 0)
        for (triangle in 0 until accel.triangleCount) {
            val ordinal = TriangleRecord.emitterOrdinal(accel.attrs, accel.recordOffset(triangle))
            assertEquals(expected[triangle], ordinal - 1)
        }
    }

    @Test
    fun theSectionMapBlockListsLightIdsByOrdinal() {
        val ids = StaticLightIds()
        val arena = arena(ids)
        val lightBase = arena.replace(section, lightsAt(0, 2, 4))
        val block = arena.sections[section]!!.mapBlock
        assertEquals(block.first + 1, lightBase)
        assertEquals(3, arena.lightIds().distinct().size)
        assertTrue(arena.lightIds().all { it >= FIRST_STATIC_LIGHT })
    }

    @Test
    fun arenasSharingIdsNeverHandOutTheSameLightOrMapBlock() {
        val ids = StaticLightIds()
        val terrain = arena(ids)
        val features = arena(ids)
        val lights = lightsAt(0)
        val a = terrain.replace(section, lights)
        val b = features.replace(section, lights)
        assertTrue(a != b)
        assertContentEquals(terrain.lightIds() + features.lightIds(), ids.slots.active.toIntArray().toList())
    }

    @Test
    fun removedLightsAreReleasedUntilTheirIdIsReused() {
        val ids = StaticLightIds()
        val arena = arena(ids)
        val lights = lightsAt(0)
        arena.replace(section, lights)
        val id = arena.lightIds().single()
        arena.replace(section, SectionLights.EMPTY)
        assertContentEquals(intArrayOf(id), ids.slots.drainReleased())
        assertContentEquals(intArrayOf(), ids.slots.drainReleased())

        arena.replace(section, lights)
        arena.replace(section, SectionLights.EMPTY)
        arena.replace(section + 1, lights)
        assertEquals(id, arena.lightIds(section + 1).single())
        assertContentEquals(intArrayOf(), ids.slots.drainReleased())
        assertEquals(2, ids.slots.generation(id))
    }

    @Test
    fun survivingLightsKeepIdAndGenerationAsTheirSectionGrowsAndShrinks() {
        val ids = StaticLightIds()
        val arena = arena(ids)
        arena.replace(section, lightsAt(0, 2))
        val two = arena.lightIds()
        val twoBlock = arena.sections[section]!!.mapBlock

        arena.replace(section, lightsAt(0, 2, 4, 6, 8))
        val five = arena.lightIds()
        assertEquals(two, five.take(2))
        assertTrue(arena.sections[section]!!.mapBlock.size >= 5 && arena.sections[section]!!.mapBlock != twoBlock)
        assertTrue(five.all { ids.slots.generation(it) == 0 })

        arena.replace(section, lightsAt(4))
        assertEquals(listOf(five[2]), arena.lightIds())
        assertEquals(0, ids.slots.generation(five[2]))
        assertEquals(listOf(1, 1, 1, 1), listOf(five[0], five[1], five[3], five[4]).map(ids.slots::generation))
        assertContentEquals(intArrayOf(five[2]), ids.slots.active.toIntArray())
    }

    @Test
    fun sectionRebuildKeepsSurvivingBlockIdsAndGenerationsStable() {
        val ids = StaticLightIds()
        val arena = arena(ids)
        arena.replace(section, lightsAt(0, 2, 4))
        val initial = arena.lightIds()

        arena.replace(section, lightsAt(4, 6))
        val rebuilt = arena.lightIds()
        assertEquals(initial[2], rebuilt[0])
        assertEquals(0, ids.slots.generation(rebuilt[0]))
        assertTrue(rebuilt[1] !in initial)
        assertEquals(0, ids.slots.generation(rebuilt[1]))
        assertEquals(listOf(1, 1), listOf(initial[0], initial[1]).map(ids.slots::generation))
    }

    @Test
    fun featureSectionOrdinalsStayStampedByCollectAcrossRebuilds() {
        val arena = arena()
        val sink = DirectFeatureSink()
        fun emit(stream: DirectFeatureStream, vararg xs: Float) {
            stream.clear()
            sink.beginOwner(stream)
            val v = sink.select(FeatureMaterial(3, cutout = false), emissionLevel = 2f)
            for (x in xs) {
                v.addVertex(x, 1f, 0f).setUv(0f, 0f)
                v.addVertex(x, 1f, 1f).setUv(0f, 1f)
                v.addVertex(x + 1f, 1f, 1f).setUv(1f, 1f)
                v.addVertex(x + 1f, 1f, 0f).setUv(1f, 0f)
            }
            sink.flush()
        }

        val initial = DirectFeatureStream().also { emit(it, 0f, 2f, 4f) }
        val initialLights = SectionLights.collect(section, initial)
        arena.replace(section, initialLights)
        assertEquals(3, initialLights.lights.size)
        for (i in 0..2) assertEquals(i + 1, TriangleRecord.emitterOrdinal(initial.opaque.quadRecords, i * TriangleRecord.UINTS))
        val initialIds = arena.lightIds()

        val edited = DirectFeatureStream().also { emit(it, 4f, 6f) }
        arena.replace(section, SectionLights.collect(section, edited))
        for (i in 0..1) assertEquals(i + 1, TriangleRecord.emitterOrdinal(edited.opaque.quadRecords, i * TriangleRecord.UINTS))
        assertEquals(initialIds[2], arena.lightIds()[0])
    }

    @Test
    fun spritePixelPoolDeduplicatesAndRebakesOnlyClosedTextureIndices() {
        val pool = SpritePixelTablePool()
        val size = BindlessTextureRegistry.packSize(16, 16)
        val blockSprite = SpritePixels(EmissiveQuads.TERRAIN_TEX, size, 0, 0, 16, 16, -1, 1f, false)
        val tex3 = SpritePixels(3 or EmissiveQuads.PARTICLE_TEX, size, 0, 0, 8, 8, -1, 1f, true)
        val tex4 = SpritePixels(4 or EmissiveQuads.PARTICLE_TEX, size, 0, 0, 8, 8, -1, 1f, true)

        val b1 = pool.retain(blockSprite)
        val p1 = pool.retain(tex3)
        val p2 = pool.retain(tex3)
        val p3 = pool.retain(tex4)
        assertEquals(p1.block, p2.block)
        assertEquals(3, pool.drainBakes(tick = false).size)

        pool.release(p1)
        assertEquals(0, pool.drainBakes(tick = false).size)

        pool.rebakeTextures(intArrayOf(3))
        assertEquals(listOf(p2), pool.drainBakes(tick = false))

        pool.release(b1)
        pool.release(p2)
        pool.release(p3)
    }

    @Test
    fun dynamicEmittersTrackDirtyIdsIncrementallyAndReuseStableIdWhenHashMatches() {
        val emitters = DynamicEmitters()
        val sink = DirectFeatureSink()
        val stream = DirectFeatureStream()

        fun emitInto(x: Float) {
            stream.sliceEmitted = false
            sink.beginOwner(stream)
            val v = sink.select(FeatureMaterial(3, cutout = false), emissionLevel = 2f)
            v.addVertex(x, 1f, 0f).setUv(0f, 0f)
            v.addVertex(x, 1f, 1f).setUv(0f, 1f)
            v.addVertex(x + 1f, 1f, 1f).setUv(1f, 1f)
            v.addVertex(x + 1f, 1f, 0f).setUv(1f, 0f)
            sink.flush()
        }

        stream.clear()
        emitInto(0f)
        val id1 = emitters.updateSlice(100L, stream, 0f, 0f, 0f, 10, 20, 30, hash = 42L)
        assertTrue(id1 >= FIRST_DYNAMIC_LIGHT)
        assertEquals(id1, TriangleRecord.emitterOrdinal(stream.opaque.quadRecords, 0))
        assertTrue(emitters.dirtyIds.contains(id1))
        assertTrue(emitters.activeChanged)

        emitters.dirtyIds.clear()
        emitters.activeChanged = false
        stream.clear()
        emitInto(0f)
        val idSame = emitters.updateSlice(100L, stream, 0f, 0f, 0f, 10, 20, 30, hash = 42L)
        assertEquals(id1, idSame)
        assertEquals(id1, TriangleRecord.emitterOrdinal(stream.opaque.quadRecords, 0))
        assertTrue(emitters.dirtyIds.isEmpty())
        assertTrue(!emitters.activeChanged)

        stream.clear()
        emitInto(0.5f)
        val idChanged = emitters.updateSlice(100L, stream, 0f, 0f, 0f, 10, 20, 30, hash = 99L)
        assertEquals(id1, idChanged)
        assertTrue(emitters.dirtyIds.contains(id1))
        assertTrue(!emitters.activeChanged)

        emitters.remove(100L)
        assertTrue(emitters.activeChanged)
        assertContentEquals(intArrayOf(id1), emitters.drainReleased())
    }
}

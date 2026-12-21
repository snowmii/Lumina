package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.EmitterFace
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.textures.BindlessTextureRegistry
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlatLightCatalogTest {
    private val section = SectionPos.asLong(-2, 0, 3)
    private val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
    private val colors = FloatArray(12) { 1f }

    private fun MeshBucketBuilder.face(x: Int, y: Float = 1f, z: Int = 0) {
        val a = x.toFloat()
        val c = z.toFloat()
        appendQuad(floatArrayOf(a, y, c, a, y, c + 1f, a + 1f, y, c + 1f, a + 1f, y, c),
            uv, colors, opaque = true, translucent = false, emissionLevel = 2f,
            cutout = false, thin = false, faceFlags = 0, cornerRainReach = 0)
    }

    private fun arena(ids: StaticLightIds = StaticLightIds()) = StaticLightArena(ids)

    private fun StaticLightArena.lightIds(key: Long = section) = sections[key]!!.lightIds.toList()

    private fun lightsAt(vararg xs: Int) =
        SectionEmitters.collect(section, MeshBucketBuilder().apply { xs.forEach { face(it) } }.build())

    @Test
    fun eachGlowingBlockIsOneLightItsTrianglesPointAt() {
        val builder = MeshBucketBuilder()
        for (x in 0..2) builder.face(x)
        builder.face(0, 0.5f)
        val mesh = builder.build()
        val lights = SectionEmitters.collect(section, mesh)
        val origin = SectionPos.of(section).origin()
        assertEquals((0..2).map { origin.offset(it, 0, 0) }, lights.lights.map { it.origin })
        assertEquals(listOf(2, 1, 1), lights.lights.map { it.quadCount })

        arena().replace(section, lights)
        val expected = listOf(0, 0, 1, 1, 2, 2, 0, 0)
        for (triangle in 0 until mesh.triangleCount) {
            val ordinal = TriangleRecord.emitterOrdinal(mesh.records, mesh.recordOffset(triangle))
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
        arena.replace(section, SectionEmitters.EMPTY)
        assertContentEquals(intArrayOf(id), ids.slots.drainReleased())
        assertContentEquals(intArrayOf(), ids.slots.drainReleased())

        arena.replace(section, lights)
        arena.replace(section, SectionEmitters.EMPTY)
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
        fun emit(vararg xs: Int) = MeshBucketBuilder().apply { xs.forEach { face(it) } }.build()

        val initial = emit(0, 2, 4)
        val initialLights = SectionEmitters.collect(section, initial)
        arena.replace(section, initialLights)
        assertEquals(3, initialLights.lights.size)
        for (i in 0..2) assertEquals(i + 1, TriangleRecord.emitterOrdinal(initial.records, initial.recordOffset(i * 2)))
        val initialIds = arena.lightIds()

        val edited = emit(4, 6)
        arena.replace(section, SectionEmitters.collect(section, edited))
        for (i in 0..1) assertEquals(i + 1, TriangleRecord.emitterOrdinal(edited.records, edited.recordOffset(i * 2)))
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
        fun emitterFace(x: Float) = EmitterFace(
            Vector3f(x, 1f, 0f), Vector3f(0f, 0f, 1f), Vector3f(1f, 0f, 0f),
            Vector2f(0f, 0f), Vector2f(0f, 1f), Vector2f(1f, 0f),
            emission = 2f, tint = -1, texture = 3, flags = 0,
        )
        val origin = BlockPos(10, 20, 30)

        val id1 = emitters.upsertOwner(100L, origin, listOf(emitterFace(0f)))
        assertTrue(id1 >= FIRST_DYNAMIC_LIGHT)
        assertTrue(emitters.dirtyIds.contains(id1))
        assertTrue(emitters.activeChanged)

        emitters.dirtyIds.clear()
        emitters.activeChanged = false
        val idSame = emitters.upsertOwner(100L, origin, listOf(emitterFace(0f)))
        assertEquals(id1, idSame)
        assertTrue(emitters.dirtyIds.isEmpty())
        assertFalse(emitters.activeChanged)

        val idChanged = emitters.upsertOwner(100L, origin, listOf(emitterFace(0.5f)))
        assertEquals(id1, idChanged)
        assertTrue(emitters.dirtyIds.contains(id1))
        assertFalse(emitters.activeChanged)

        emitters.remove(100L)
        assertTrue(emitters.activeChanged)
        assertContentEquals(intArrayOf(id1), emitters.drainReleased())
    }
}

package me.snowmii.lumina.scene.terrain

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.BuiltBlas
import me.snowmii.lumina.scene.NoOpLightSink
import me.snowmii.lumina.scene.StaticBlas
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class TerrainSectionsTest {
    private fun solidBlas() = StaticBlas(BuiltBlas(0, 0, 0, emptyList()), 0, 1, 0, 0, 1, true, false, 0, false, emptyList())

    private fun distance(key: Long) = SectionPos.x(key) * SectionPos.x(key) + SectionPos.y(key) * SectionPos.y(key) +
        SectionPos.z(key) * SectionPos.z(key)

    @Test
    fun picksTheNearestEligibleSectionsNearestFirst() {
        val random = Random(1)
        val pending = LongOpenHashSet()
        repeat(2000) { pending.add(SectionPos.asLong(random.nextInt(-20, 20), random.nextInt(-8, 8), random.nextInt(-20, 20))) }
        val eligible = { key: Long -> SectionPos.x(key) % 3 != 0 }
        for (limit in listOf(0, 1, 16, 5000)) {
            val picked = nearestSections(pending.iterator(), 0, 0, 0, limit, eligible)
            assertEquals(pending.filter(eligible).map(::distance).sorted().take(limit), picked.map(::distance))
            assertEquals(picked.size, picked.filter(eligible).distinct().size)
        }
    }

    @Test
    fun unloadingAColumnForgetsOnlyItsOwnSections() {
        val sections = TerrainSections(NoOpLightSink)
        val gone = SectionPos.asLong(3, 0, -2)
        val waiting = SectionPos.asLong(3, 1, -2)
        val kept = SectionPos.asLong(4, 0, -2)
        for (key in listOf(gone, waiting, kept)) sections.load(key, onlyAir = false)
        for (key in listOf(gone, kept)) {
            sections.takeRequestToken(key); sections.install(key, null, 0)
        }
        sections.unloadColumn(ChunkPos(3, -2), -4..19)
        assertEquals(setOf(kept), sections.sections.keys.toSet())
        assertEquals(0, sections.nextToMesh(0, 0, 0, 16) { true }.size)
    }

    @Test
    fun editedSectionKeepsItsGeometryUntilTheNewMeshLands() {
        val sections = TerrainSections(NoOpLightSink)
        val key = SectionPos.asLong(0, 0, 0)
        val old = solidBlas()
        sections.load(key, onlyAir = false)
        val first = sections.takeRequestToken(key)
        assertEquals(listOf(key), sections.proxyKeys().toList())
        sections.install(key, old, 0)

        sections.markDirty(BlockPos(8, 8, 8))
        val second = sections.takeRequestToken(key)
        assertEquals(emptyList(), sections.proxyKeys().toList())
        assertEquals(setOf(key), sections.builtKeys.toSet())
        assertEquals(false, sections.isCurrent(MeshResult(key, first, null, emptyList())))
        assertEquals(true, sections.isCurrent(MeshResult(key, second, null, emptyList())))
        assertEquals(old, sections.install(key, null, 0))
    }

    @Test
    fun changingWhatMeshesContainRebuildsFinishedAndUnfinishedSections() {
        val sections = TerrainSections(NoOpLightSink)
        val built = SectionPos.asLong(1, 0, 0)
        val meshing = SectionPos.asLong(2, 0, 0)
        val waiting = SectionPos.asLong(3, 0, 0)
        val air = SectionPos.asLong(4, 0, 0)
        for (key in listOf(built, meshing, waiting)) sections.load(key, onlyAir = false)
        sections.load(air, onlyAir = true)
        for (key in listOf(built, meshing)) sections.takeRequestToken(key)
        sections.install(built, solidBlas(), 0)

        sections.remeshAll()
        assertEquals(listOf(built, meshing, waiting), sections.nextToMesh(0, 0, 0, 16) { true }.toList())
        assertEquals(setOf(built), sections.builtKeys.toSet())
    }

    @Test
    fun sectionsRaysHitAreMeshedBeforeNearerOnes() {
        val sections = TerrainSections(NoOpLightSink)
        val near = SectionPos.asLong(1, 0, 0)
        val visible = SectionPos.asLong(9, 0, 0)
        val air = SectionPos.asLong(0, 9, 0)
        for (key in listOf(near, visible)) sections.load(key, onlyAir = false)
        sections.load(air, onlyAir = true)
        sections.rayHit(visible)
        assertEquals(listOf(visible, near), sections.nextToMesh(0, 0, 0, 16) { true }.toList())

        sections.markDirty(BlockPos(8, 9 * 16 + 8, 8))
        assertEquals(setOf(near, visible), sections.proxyKeys().toSet())
        assertEquals(true, air in sections.nextToMesh(0, 0, 0, 16) { true })
    }
}

package me.snowmii.lumina.scene.terrain

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.NoOpLightSink
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class TerrainSectionsTest {
    private fun distance(key: Long) = SectionPos.x(key) * SectionPos.x(key) + SectionPos.y(key) * SectionPos.y(key) +
        SectionPos.z(key) * SectionPos.z(key)

    @Test
    fun picksTheNearestEligibleSectionsNearestFirst() {
        val random = Random(1)
        val pending = LongOpenHashSet()
        repeat(2000) { pending.add(SectionPos.asLong(random.nextInt(-20, 20), random.nextInt(-8, 8), random.nextInt(-20, 20))) }
        val eligible = { key: Long -> SectionPos.x(key) % 3 != 0 }
        for (limit in listOf(0, 1, 16, 5000)) {
            val picked = selectNearestRequests(pending.iterator(), 0, 0, 0, limit, eligible)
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
        for (key in listOf(gone, waiting, kept)) sections.request(key)
        for (key in listOf(gone, kept)) sections.installBuilt(key, sections.takeRequestToken(key), null, 0)
        sections.unloadColumn(ChunkPos(3, -2), -4..19)
        assertEquals(setOf(kept), sections.sections.keys.toSet())
        assertEquals(0, sections.pendingRequests.size)
    }
}

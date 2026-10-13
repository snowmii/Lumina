package me.snowmii.lumina.engine.accel

import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LoadedSectionDomainCacheTest {
    @Test
    fun unchangedFramesReuseDomainAndChunkChangesRefreshLoadedColumns() {
        val cache = LoadedSectionDomainCache()
        val world = Any()
        var queries = 0
        var loaded = true
        fun domain(revision: Long) = cache.get(world, revision, SectionPos.asLong(0, 0, 0), 1, 0..2) { _, _ ->
            queries++
            loaded
        }
        val first = domain(1)
        assertEquals(9, queries)
        repeat(100) { assertSame(first, domain(1)) }
        assertEquals(9, queries)
        loaded = false
        val unloaded = domain(2)
        assertNotSame(first, unloaded)
        assertTrue(first.contains(SectionPos.asLong(0, 1, 0)))
        assertFalse(unloaded.contains(SectionPos.asLong(0, 1, 0)))
        loaded = true
        assertTrue(domain(3).contains(SectionPos.asLong(0, 1, 0)))
        assertEquals(27, queries)
    }

    @Test
    fun worldCameraRadiusHeightAndClearInvalidateDomain() {
        val cache = LoadedSectionDomainCache()
        val world = Any()
        fun domain(worldKey: Any = world, x: Int = 0, z: Int = 0, radius: Int = 1, height: IntRange = 0..2) =
            cache.get(worldKey, 1, SectionPos.asLong(x, 0, z), radius, height) { _, _ -> true }
        var previous = domain()
        for (next in listOf(domain(x = 1), domain(x = 1, z = 1), domain(radius = 2),
            domain(height = -1..2), domain(worldKey = Any()))) {
            assertNotSame(previous, next)
            previous = next
        }
        val beforeClear = domain()
        cache.clear()
        assertNotSame(beforeClear, domain())
    }
}

package me.snowmii.lumina.engine.render

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import net.minecraft.client.renderer.DynamicGpuData

class IndexedDrawCacheTest {
    @Test
    fun `reuses only records with the same five fields`() {
        val cache = IndexedDrawCache()

        val first = createOrReuse(cache, DrawArgs(36, 1, 4, 12, 7))

        assertSame(first, createOrReuse(cache, DrawArgs(36, 1, 4, 12, 7)))
        assertNotSame(first, createOrReuse(cache, DrawArgs(36, 1, 5, 12, 7)))
        assertNotSame(first, createOrReuse(cache, DrawArgs(36, 1, 4, 13, 7)))
        assertNotSame(first, createOrReuse(cache, DrawArgs(36, 1, 4, 12, 8)))
        assertNotSame(first, createOrReuse(cache, DrawArgs(37, 1, 4, 12, 7)))
        assertNotSame(first, createOrReuse(cache, DrawArgs(36, 2, 4, 12, 7)))
    }

    @Test
    fun `hash collisions do not return a record with different draw arguments`() {
        val cache = IndexedDrawCache()
        val firstAtSlot = IntArray(IndexedDrawCache.CAPACITY) { -1 }
        var collision: Pair<Int, Int>? = null

        for (indexCount in 1..(IndexedDrawCache.CAPACITY * 2)) {
            val slot = IndexedDrawCache.slot(indexCount, 1, 0, 0, 0)
            val previous = firstAtSlot[slot]
            if (previous >= 0) {
                collision = previous to indexCount
                break
            }
            firstAtSlot[slot] = indexCount
        }

        val (firstCount, secondCount) = collision ?: error("Expected a bounded-cache collision")
        val first = createOrReuse(cache, DrawArgs(firstCount, 1, 0, 0, 0))
        val second = createOrReuse(cache, DrawArgs(secondCount, 1, 0, 0, 0))
        assertNotSame(first, second)
        val evictedFirst = createOrReuse(cache, DrawArgs(firstCount, 1, 0, 0, 0))
        assertNotSame(first, evictedFirst)
        assertSame(evictedFirst, createOrReuse(cache, DrawArgs(firstCount, 1, 0, 0, 0)))
        assertEquals(1, cache.hits())
        assertEquals(3, cache.misses())
    }

    @Test
    fun `does not memoize an operation result whose fields differ from the request`() {
        val cache = IndexedDrawCache()
        val created = DynamicGpuData.IndexedDraw(99, 1, 0, 0, 0)

        assertNull(cache.find(36, 1, 0, 0, 0))
        assertSame(created, cache.store(36, 1, 0, 0, 0, created))
        assertNull(cache.find(36, 1, 0, 0, 0))
        assertEquals(0, cache.hits())
        assertEquals(2, cache.misses())
    }

    private fun createOrReuse(cache: IndexedDrawCache, args: DrawArgs): DynamicGpuData.IndexedDraw {
        cache.find(args.indexCount, args.instanceCount, args.firstIndex, args.baseVertex, args.baseInstance)
            ?.let { return it }
        val created = DynamicGpuData.IndexedDraw(
            args.indexCount,
            args.instanceCount,
            args.firstIndex,
            args.baseVertex,
            args.baseInstance,
        )
        return cache.store(
            args.indexCount,
            args.instanceCount,
            args.firstIndex,
            args.baseVertex,
            args.baseInstance,
            created,
        )
    }

    private data class DrawArgs(
        val indexCount: Int,
        val instanceCount: Int,
        val firstIndex: Int,
        val baseVertex: Int,
        val baseInstance: Int,
    )
}

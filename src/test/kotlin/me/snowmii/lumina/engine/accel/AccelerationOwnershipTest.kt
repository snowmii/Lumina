package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.GpuCompletionToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccelerationOwnershipTest {
    @Test
    fun arenaChunkDoublesWithinHalfTheBudgetHeadroom() {
        assertEquals(64L, arenaChunkBytes(needed = 8, reserved = 64, headroom = Long.MAX_VALUE))
        assertEquals(40L, arenaChunkBytes(needed = 8, reserved = 64, headroom = 80))
        assertEquals(30L, arenaChunkBytes(needed = 30, reserved = 64, headroom = 40))
        assertNull(arenaChunkBytes(needed = 50, reserved = 64, headroom = 40))
    }

    @Test
    fun bestFitUsesSmallestSufficientHole() {
        val allocator = BestFitSuballocator(128)
        val large = assertNotNull(allocator.allocate(48))
        assertNotNull(allocator.allocate(1))
        val small = assertNotNull(allocator.allocate(16))
        assertNotNull(allocator.allocate(63))
        allocator.free(large)
        allocator.free(small)
        assertEquals(49L, assertNotNull(allocator.allocate(16)).offset)
        assertEquals(0L, assertNotNull(allocator.allocate(48)).offset)
    }

    @Test
    fun bestFitPreservesLargeRangesAndSkipsAlignmentIncompatibleHoles() {
        val allocator = BestFitSuballocator(128)
        val large = assertNotNull(allocator.allocate(48))
        val guard = assertNotNull(allocator.allocate(1))
        val small = assertNotNull(allocator.allocate(16))
        val tailGuard = assertNotNull(allocator.allocate(63))
        allocator.free(large)
        allocator.free(small)
        val aligned = assertNotNull(allocator.allocate(16, 16))
        assertEquals(0L, aligned.offset)
        val exact = assertNotNull(allocator.allocate(16))
        assertEquals(49L, exact.offset)
        allocator.free(aligned)
        allocator.free(exact)
        allocator.free(guard)
        allocator.free(tailGuard)
        assertEquals(0L, assertNotNull(allocator.allocate(128)).offset)
    }

    @Test
    fun staleAndForeignAllocationsCannotFreeReusedRanges() {
        val allocator = BestFitSuballocator(32)
        val stale = assertNotNull(allocator.allocate(32))
        allocator.free(stale)
        val current = assertNotNull(allocator.allocate(32))
        val foreign = assertNotNull(BestFitSuballocator(32).allocate(32))
        assertFailsWith<IllegalStateException> { allocator.free(stale) }
        assertFailsWith<IllegalStateException> { allocator.free(foreign) }
        assertEquals(32L, allocator.liveBytes())
        allocator.free(current)
        assertEquals(32L, allocator.freeBytes())
    }

    @Test
    fun fragmentedMixedAlignmentAllocationsStayDisjointAndFullyCoalesce() {
        val allocator = BestFitSuballocator(65536)
        val random = kotlin.random.Random(42)
        val live = ArrayList<BestFitSuballocator.Allocation>()
        repeat(10000) {
            if (live.isNotEmpty() && random.nextInt(3) == 0) {
                allocator.free(live.removeAt(random.nextInt(live.size)))
            } else {
                val size = random.nextLong(1, 1025)
                val alignment = 1L shl random.nextInt(9)
                allocator.allocate(size, alignment)?.let { allocation ->
                    assertEquals(0L, allocation.offset % alignment)
                    assertTrue(allocation.offset >= 0 && allocation.offset + size <= allocator.capacity)
                    assertTrue(live.none { other ->
                        allocation.offset < other.offset + other.size && other.offset < allocation.offset + size
                    })
                    live += allocation
                }
            }
            assertEquals(live.sumOf { it.size }, allocator.liveBytes())
        }
        live.shuffled(random).forEach(allocator::free)
        assertEquals(65536L, allocator.freeBytes())
        assertEquals(0L, assertNotNull(allocator.allocate(65536)).offset)
    }

    @Test
    fun firstFitReusesAndCoalescesRanges() {
        val allocator = BestFitSuballocator(64)
        val first = assertNotNull(allocator.allocate(8, 8))
        val second = assertNotNull(allocator.allocate(16, 16))
        assertEquals(0, first.offset)
        assertEquals(16, second.offset)

        allocator.free(first)
        allocator.free(second)
        assertEquals(64, allocator.freeBytes())
        assertEquals(0, assertNotNull(allocator.allocate(64)).offset)
    }

    @Test
    fun firstFitRejectsOverlapByConstructionAndDoubleFree() {
        val allocator = BestFitSuballocator(16)
        val allocation = assertNotNull(allocator.allocate(16))
        assertNull(allocator.allocate(1))
        allocator.free(allocation)
        assertFailsWith<IllegalStateException> { allocator.free(allocation) }
    }

    @Test
    fun completionRingDefersInsteadOfReusingBusySlots() {
        val ring = CompletionRing(3)
        val completed = GpuCompletionToken(1, 0)
        val first = assertNotNull(ring.acquire(completed))
        ring.markUsed(first, GpuCompletionToken(1, 3))
        val second = assertNotNull(ring.acquire(completed, first))
        ring.markUsed(second, GpuCompletionToken(1, 3))
        val third = assertNotNull(ring.acquire(completed, second))
        ring.markUsed(third, GpuCompletionToken(1, 3))

        assertNull(ring.acquire(completed, third))
        assertEquals(1, ring.deferrals)
    }
}

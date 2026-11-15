package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.GpuCompletionToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccelerationOwnershipTest {
    private class RetirementContext {
        private val callbacks = ArrayList<Runnable>()
        val context = VulkanContext.fromNativeHandles(4L, 0, { null }, { }, { callbacks += it })
        private val tokens = listOf(context.lastSubmittedToken()) + (1..12).map { context.enqueueOnEngineEncoder(null) }
        fun token(value: Int): GpuCompletionToken = tokens[value]
        fun collect(value: Int) {
            while (context.completedToken().value() < value) callbacks.removeFirst().run()
        }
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
    fun buildPlannerUsesFullTransientArenaBudget() {
        val cap = 96L * 1024L * 1024L
        val planner = AccelerationBuildPlanner(maxBuilds = 1, maxTriangles = 1, maxTransientBytes = cap)
        val cost = AccelerationBuildCost(1, cap, 0, 0, 0, 0, 0)
        assertTrue(planner.admit(cost))
        assertTrue(!planner.admit(cost.copy(stagingBytes = 1)))
    }

    @Test
    fun buildPlannerRejectsWorkWhenAnyFixedBudgetWouldOverflow() {
        val planner = AccelerationBuildPlanner(maxBuilds = 2, maxTriangles = 10, maxTransientBytes = 100)
        fun cost(triangles: Int, bytes: Long) = AccelerationBuildCost(
            triangles, bytes, 0, 0, 0, 0, 0,
        )

        assertTrue(planner.admit(cost(4, 40)))
        assertTrue(!planner.admit(cost(7, 10)))
        assertTrue(!planner.admit(cost(1, 61)))
        assertTrue(planner.admit(cost(6, 60)))
        assertTrue(!planner.admit(cost(0, 0)))
        assertEquals(100, planner.transientBytes)
    }

    @Test
    fun transientLimitIncludesTlasReservation() {
        val planner = AccelerationBuildPlanner(4, 30_000, 100)
        assertTrue(planner.reserveTransient(20))
        assertTrue(!planner.admit(AccelerationBuildCost(30_001, 81, 0, 0, 0, 0, 0)))
        assertTrue(planner.admit(AccelerationBuildCost(30_001, 80, 0, 0, 0, 0, 0)))
        assertTrue(!planner.admit(AccelerationBuildCost(1, 0, 0, 0, 0, 0, 0)))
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

    @Test
    fun sceneSnapshotRetiresOnlyWhenLastUseCompletesAndPinCloses() {
        var destroyed = false
        val retirement = RetirementContext()
        val context = retirement.context
        val resource = object : SnapshotResource(retirement.token(2)) {
            override fun close() {
                destroyed = true
            }
        }
        val snapshot = SceneSnapshot(mapOf(42L to resource))
        val pin = snapshot.pin()
        val otherPin = snapshot.pin()
        snapshot.release(context)
        assertFalse(destroyed)

        pin.markSubmitted(retirement.token(5))
        pin.markSubmitted(retirement.token(3))
        pin.close(context)
        otherPin.markSubmitted(retirement.token(4))
        otherPin.close(context)
        assertFalse(destroyed)

        retirement.collect(4)
        assertFalse(destroyed)

        retirement.collect(5)
        assertTrue(destroyed)
    }

    @Test
    fun sharedResourceWaitsForBothSnapshotsAndLatestOwnerUse() {
        var destroyed = 0
        val retirement = RetirementContext()
        val context = retirement.context
        val resource = object : SnapshotResource(retirement.token(0)) {
            override fun close() { destroyed++ }
        }
        val first = SceneSnapshot(mapOf(1L to resource))
        val second = SceneSnapshot(mapOf(1L to resource))
        val pin = first.pin()
        first.markUsed(retirement.token(9))
        pin.markSubmitted(retirement.token(4))
        pin.close(context)
        pin.close(context)
        first.release(context)
        retirement.collect(8)
        assertEquals(0, destroyed)
        second.markUsed(retirement.token(6))
        second.release(context)
        retirement.collect(8)
        assertEquals(0, destroyed)
        retirement.collect(9)
        assertEquals(1, destroyed)
    }

    @Test
    fun successorPreservesPinnedResourcesAndLatestSharedGroupUse() {
        val destroyed = ArrayList<Int>()
        val retirement = RetirementContext()
        val context = retirement.context
        fun resource(id: Int) = object : SnapshotResource(retirement.token(0)) {
            override fun close() { destroyed += id }
        }
        val original = resource(1)
        val unchanged = resource(2)
        val replacement = resource(3)
        val first = SceneSnapshot(mapOf(1L to original, 2L to unchanged))
        val pin = first.pin()
        val second = first.successor(mapOf(1L to replacement, 2L to unchanged), setOf(1L))
        first.release(context)
        second.markUsed(retirement.token(8))
        pin.markSubmitted(retirement.token(10))
        pin.close(context)
        retirement.collect(9)
        assertTrue(destroyed.isEmpty())
        retirement.collect(10)
        assertEquals(listOf(1), destroyed)
        val third = second.successor(mapOf(2L to unchanged), setOf(1L))
        second.release(context)
        retirement.collect(10)
        assertEquals(setOf(1, 3), destroyed.toSet())
        third.markUsed(retirement.token(12))
        third.release(context)
        retirement.collect(11)
        assertEquals(setOf(1, 3), destroyed.toSet())
        retirement.collect(12)
        assertEquals(setOf(1, 2, 3), destroyed.toSet())
    }
}

package me.snowmii.lumina.engine.accel

import me.snowmii.vklib.api.GpuCompletionToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccelerationOwnershipTest {
    @Test
    fun firstFitReusesAndCoalescesRanges() {
        val allocator = FirstFitSuballocator(64)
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
        val allocator = FirstFitSuballocator(16)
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
    fun transientPlannerAccountsEveryClassUntilTokenCompletes() {
        val planner = TransientArenaPlanner(128)
        val token = GpuCompletionToken(1, 2)
        TransientClass.entries.forEach { planner.reserve(it, 8, 8) }
        val batch = planner.seal(token)
        assertEquals(48, batch.bytes)
        assertEquals(TransientClass.entries.toSet(), batch.reservations.map { it.kind }.toSet())

        planner.reclaim(GpuCompletionToken(1, 1))
        assertEquals(48, planner.liveBytes())
        planner.reclaim(token)
        assertEquals(0, planner.liveBytes())
    }

    @Test
    fun tokenFreeListNeverCollectsBeforeCompletion() {
        val freed = ArrayList<Int>()
        val list = TokenFreeList()
        list.retire(GpuCompletionToken(1, 4)) { freed += 4 }
        list.retire(GpuCompletionToken(1, 2)) { freed += 2 }

        list.collect(GpuCompletionToken(1, 3))
        assertEquals(listOf(2), freed)
        assertEquals(1, list.size())
        list.collect(GpuCompletionToken(1, 4))
        assertEquals(listOf(2, 4), freed)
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
        val resource = object : SnapshotResource(GpuCompletionToken(1, 2)) {
            override fun destroyResource() {
                destroyed = true
            }
        }
        val freeList = TokenFreeList()
        val snapshot = SceneSnapshot(mapOf(42L to resource))
        val pin = snapshot.pin()
        snapshot.release(freeList)
        assertFalse(destroyed)

        pin.markSubmitted(GpuCompletionToken(1, 5))
        pin.close(freeList)
        assertFalse(destroyed)

        freeList.collect(GpuCompletionToken(1, 4))
        assertFalse(destroyed)

        freeList.collect(GpuCompletionToken(1, 5))
        assertTrue(destroyed)
    }
}

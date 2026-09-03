package me.snowmii.lumina.engine

import me.snowmii.vklib.api.GpuCompletionToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        assertEquals(first, ring.acquire(GpuCompletionToken(1, 3), third))
    }

    @Test
    fun snapshotNeedsCpuReleaseAndLastGpuTokenBeforeDestroy() {
        val destroyed = ArrayList<String>()
        val initial = GpuCompletionToken(1, 0)
        val resource = object : SnapshotResource(initial) {
            override fun destroyResource() { destroyed += "resource" }
        }
        val freeList = TokenFreeList()
        val snapshot = SceneSnapshot(mapOf(7L to resource))
        val pin = snapshot.pin()
        pin.markSubmitted(GpuCompletionToken(1, 5))
        snapshot.release(freeList)
        freeList.collect(GpuCompletionToken(1, 5))
        assertTrue(destroyed.isEmpty())

        pin.close(freeList)
        assertTrue(destroyed.isEmpty())
        freeList.collect(GpuCompletionToken(1, 5))
        assertEquals(listOf("resource"), destroyed)
    }

    private fun createPacket(
        key: Long,
        x: Int = net.minecraft.core.SectionPos.x(key),
        y: Int = net.minecraft.core.SectionPos.y(key),
        z: Int = net.minecraft.core.SectionPos.z(key),
        revision: Int = 1,
        sourceRevision: Long = 1L,
        epoch: Long = 1L,
        triangleCount: Int = 10,
        scratchBytes: Long = 1024L,
        storageBytes: Long = 1024L,
    ): SectionBuildPacket {
        val prepared = PreparedBlas(
            vertices = FloatArray(triangleCount * 9),
            primitiveRefs = IntArray(triangleCount),
            opaqueTriCount = triangleCount,
            geometryCounts = intArrayOf(triangleCount),
            meshes = emptyMap(),
        )
        val sizing = BlasSizing(scratchBytes, storageBytes)
        val cost = AccelerationBuildCost(
            triangles = triangleCount,
            stagingBytes = triangleCount * 36L,
            expandedVertexBytes = triangleCount * 36L,
            metadataBytes = 64L,
            accelerationStorageBytes = storageBytes,
            instanceBytes = 0L,
            scratchBytes = scratchBytes,
        )
        return SectionBuildPacket(
            key = key,
            epoch = epoch,
            sectionX = x,
            sectionY = y,
            sectionZ = z,
            accel = SectionAccelArrays.EMPTY,
            prepared = prepared,
            sourceRevision = sourceRevision,
            revision = revision,
            sizing = sizing,
            cost = cost,
        )
    }

    @Test
    fun schedulerCoalescesPendingBuildsAndRejectsStale() {
        val scheduler = AccelerationBuildScheduler()
        val key = net.minecraft.core.SectionPos.asLong(1, 2, 3)

        val packet1 = createPacket(key, revision = 1, sourceRevision = 10L)
        assertTrue(scheduler.offerBuild(packet1))
        assertEquals(packet1, scheduler.getPendingBuild(key))

        // Newer revision replaces pending packet (coalescing)
        val packet2 = createPacket(key, revision = 2, sourceRevision = 20L)
        assertTrue(scheduler.offerBuild(packet2))
        assertEquals(packet2, scheduler.getPendingBuild(key))

        // Stale revision is rejected and superseded packet stays
        val stalePacket = createPacket(key, revision = 1, sourceRevision = 5L)
        assertTrue(!scheduler.offerBuild(stalePacket))
        assertEquals(packet2, scheduler.getPendingBuild(key))
    }

    @Test
    fun schedulerDropsPendingBuildOnRetire() {
        val scheduler = AccelerationBuildScheduler()
        val key = net.minecraft.core.SectionPos.asLong(5, 5, 5)

        val packet = createPacket(key)
        scheduler.offerBuild(packet)
        assertTrue(scheduler.hasPendingBuilds())

        scheduler.offerRetire(key)
        assertTrue(!scheduler.hasPendingBuilds())
        assertTrue(scheduler.hasPendingRetires())
    }

    @Test
    fun schedulerSortsBuildsNearestToCamera() {
        val scheduler = AccelerationBuildScheduler()
        val farKey = net.minecraft.core.SectionPos.asLong(0, 0, 10)
        val nearKey = net.minecraft.core.SectionPos.asLong(0, 0, 2)
        val midKey = net.minecraft.core.SectionPos.asLong(0, 0, 5)

        scheduler.offerBuild(createPacket(farKey, z = 10))
        scheduler.offerBuild(createPacket(nearKey, z = 2))
        scheduler.offerBuild(createPacket(midKey, z = 5))

        val schedule = scheduler.schedule(
            cameraSectionX = 0,
            cameraSectionY = 0,
            cameraSectionZ = 0,
            sectionRadius = 16,
            reachableSections = null,
            currentResidentKeys = emptySet(),
            isResidentUpToDate = { _, _ -> false },
            availableTransientBytes = 100_000_000L,
            currentEpoch = 1L,
        )

        assertEquals(3, schedule.builds.size)
        assertEquals(nearKey, schedule.builds[0].key)
        assertEquals(midKey, schedule.builds[1].key)
        assertEquals(farKey, schedule.builds[2].key)
    }

    @Test
    fun schedulerEnforcesFixedBudgetsPerFrame() {
        val scheduler = AccelerationBuildScheduler(maxBuildsPerFrame = 2, maxTrianglesPerFrame = 25)
        val key1 = net.minecraft.core.SectionPos.asLong(0, 0, 1)
        val key2 = net.minecraft.core.SectionPos.asLong(0, 0, 2)
        val key3 = net.minecraft.core.SectionPos.asLong(0, 0, 3)

        scheduler.offerBuild(createPacket(key1, z = 1, triangleCount = 10))
        scheduler.offerBuild(createPacket(key2, z = 2, triangleCount = 10))
        scheduler.offerBuild(createPacket(key3, z = 3, triangleCount = 10))

        // Frame 1: maxBuilds = 2, so only key1 and key2 admitted
        val frame1 = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0, sectionRadius = 16,
            reachableSections = null, currentResidentKeys = emptySet(), isResidentUpToDate = { _, _ -> false },
            availableTransientBytes = 100_000_000L, currentEpoch = 1L,
        )
        assertEquals(2, frame1.builds.size)
        assertEquals(listOf(key1, key2), frame1.builds.map { it.key })
        assertEquals(1, scheduler.pendingBuildCount())

        // Frame 2: remaining key3 is admitted
        val frame2 = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0, sectionRadius = 16,
            reachableSections = null, currentResidentKeys = setOf(key1, key2), isResidentUpToDate = { k, _ -> k in setOf(key1, key2) },
            availableTransientBytes = 100_000_000L, currentEpoch = 1L,
        )
        assertEquals(1, frame2.builds.size)
        assertEquals(key3, frame2.builds[0].key)
        assertEquals(0, scheduler.pendingBuildCount())
    }

    @Test
    fun schedulerBoundsRetiresPerFrame() {
        val scheduler = AccelerationBuildScheduler(maxRetiresPerFrame = 3)
        val residentKeys = (1..10).map { net.minecraft.core.SectionPos.asLong(it, 0, 0) }.toSet()
        residentKeys.forEach { scheduler.offerRetire(it) }

        // Frame 1: pops first 3
        val frame1 = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0, sectionRadius = 16,
            reachableSections = null, currentResidentKeys = residentKeys, isResidentUpToDate = { _, _ -> false },
            availableTransientBytes = 100_000_000L, currentEpoch = 1L,
        )
        assertEquals(3, frame1.retires.size)

        // Remaining resident keys after first 3 retired
        val remainingAfterFrame1 = residentKeys - frame1.retires.toSet()

        // Frame 2: pops next 3
        val frame2 = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0, sectionRadius = 16,
            reachableSections = null, currentResidentKeys = remainingAfterFrame1, isResidentUpToDate = { _, _ -> false },
            availableTransientBytes = 100_000_000L, currentEpoch = 1L,
        )
        assertEquals(3, frame2.retires.size)
    }

    @Test
    fun schedulerRejectsOversizedScratch() {
        val scheduler = AccelerationBuildScheduler(maxScratchBytes = 2048L)
        val key = net.minecraft.core.SectionPos.asLong(1, 1, 1)
        val oversizedPacket = createPacket(key, scratchBytes = 4096L)

        scheduler.offerBuild(oversizedPacket)
        val schedule = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0, sectionRadius = 16,
            reachableSections = null, currentResidentKeys = emptySet(), isResidentUpToDate = { _, _ -> false },
            availableTransientBytes = 100_000_000L, currentEpoch = 1L,
        )
        assertTrue(schedule.builds.isEmpty())
        assertEquals(0, scheduler.pendingBuildCount())
    }

    @Test
    fun schedulerDropsOutdatedEpoch() {
        val scheduler = AccelerationBuildScheduler()
        val key = net.minecraft.core.SectionPos.asLong(1, 1, 1)
        scheduler.offerBuild(createPacket(key, epoch = 1L))

        val schedule = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0, sectionRadius = 16,
            reachableSections = null, currentResidentKeys = emptySet(), isResidentUpToDate = { _, _ -> false },
            availableTransientBytes = 100_000_000L, currentEpoch = 2L,
        )
        assertTrue(schedule.builds.isEmpty())
        assertEquals(0, scheduler.pendingBuildCount())
    }

    @Test
    fun schedulerCullsUnreachableSections() {
        val scheduler = AccelerationBuildScheduler()
        val reachableKey = net.minecraft.core.SectionPos.asLong(0, 0, 1)
        val unreachableKey = net.minecraft.core.SectionPos.asLong(0, 0, 2)

        scheduler.offerBuild(createPacket(reachableKey, z = 1))
        scheduler.offerBuild(createPacket(unreachableKey, z = 2))

        val schedule = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0, sectionRadius = 16,
            reachableSections = setOf(reachableKey), currentResidentKeys = setOf(unreachableKey),
            isResidentUpToDate = { _, _ -> false }, availableTransientBytes = 100_000_000L, currentEpoch = 1L,
        )

        assertEquals(listOf(reachableKey), schedule.builds.map { it.key })
        // Unreachable key was dropped from pending builds and queued for retire
        assertEquals(0, scheduler.pendingBuildCount())
    }
}

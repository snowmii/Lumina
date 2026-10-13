package me.snowmii.lumina.engine.accel

import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AccelerationSchedulerTest {
    private val epoch = 7L

    private fun packet(x: Int, triangles: Int = 10, revision: Int = 1, bytes: Long = 10) = SectionBuildPacket(
        key = SectionPos.asLong(x, 0, 0), epoch = epoch,
        sectionX = x, sectionY = 0, sectionZ = 0,
        accel = SectionAccelArrays.EMPTY,
        prepared = PreparedBlas(FloatArray(0), triangles, intArrayOf(triangles)),
        sourceRevision = revision.toLong(), revision = revision,
        cost = AccelerationBuildCost(triangles, bytes, 0, 0, 0, 0, 0),
    )

    private fun AccelerationBuildScheduler.select(
        residents: Set<Long> = emptySet(), reachable: Set<Long>? = null, bytes: Long = Long.MAX_VALUE,
    ) = schedule(0, 0, 0, 32, reachable, residents, { _, _ -> false }, bytes, epoch)

    @Test
    fun candidateReuseStillTracksBudgetCameraEpochAndPacketChanges() {
        val scheduler = AccelerationBuildScheduler(maxBuildsPerFrame = 1)
        val first = packet(0, bytes = 20)
        val second = packet(1, bytes = 10)
        scheduler.offerBuild(first)
        scheduler.offerBuild(second)
        assertEquals(listOf(second), scheduler.select(bytes = 10).builds)
        assertEquals(listOf(first), scheduler.select(bytes = 20).builds)
        val newest = packet(0, revision = 2, bytes = 20)
        scheduler.offerBuild(newest)
        assertEquals(listOf(newest), scheduler.select().builds)
        assertEquals(listOf(second), scheduler.schedule(1, 0, 0, 32, null, emptySet(),
            { _, _ -> false }, Long.MAX_VALUE, epoch).builds)
        scheduler.offerRetire(second.key)
        assertEquals(listOf(newest), scheduler.select().builds)
        assertTrue(scheduler.schedule(0, 0, 0, 32, null, emptySet(),
            { _, _ -> false }, Long.MAX_VALUE, epoch + 1).builds.isEmpty())
    }

    @Test
    fun pendingTopologyPrioritizesResidentEditsThenAdmitsDiscovery() {
        val scheduler = AccelerationBuildScheduler(maxBuildsPerFrame = 2)
        val stale = packet(1, revision = 1)
        val edited = packet(1, revision = 3)
        val removed = packet(2, triangles = 0, revision = 2)
        val discovered = packet(0)
        val retiring = packet(3).key
        val residents = setOf(edited.key, removed.key, retiring)
        scheduler.offerBuild(stale)
        scheduler.offerBuild(edited)
        scheduler.offerBuild(removed)
        scheduler.offerBuild(discovered)
        scheduler.offerRetire(retiring)
        fun selectPending(bytes: Long = Long.MAX_VALUE) = scheduler.schedule(
            0, 0, 0, 32, emptySet(), residents, { _, _ -> false }, bytes, epoch,
            topologyReady = false,
        )
        repeat(2) {
            val selected = selectPending()
            assertEquals(listOf(edited, removed), selected.builds)
            assertEquals(listOf(retiring), selected.retires)
        }
        assertEquals(listOf(removed), selectPending(bytes = 0).builds)
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(stale.key, stale.revision, epoch)))
        assertSame(edited, scheduler.getPendingBuild(edited.key))
        scheduler.acknowledgeBuilds(listOf(
            SectionAccelBuild(edited.key, edited.revision, epoch),
            SectionAccelBuild(removed.key, removed.revision, epoch),
        ))
        assertEquals(listOf(discovered), selectPending().builds)
        val ready = scheduler.select(residents)
        assertEquals(listOf(discovered), ready.builds)
        assertEquals(listOf(retiring), ready.retires)
    }

    @Test
    fun residentEditsPrecedeDiscoveryWithinTheExistingBudget() {
        val scheduler = AccelerationBuildScheduler(maxBuildsPerFrame = 1)
        val discovered = packet(0)
        val nearEdit = packet(2)
        val farEdit = packet(5)
        scheduler.offerBuild(discovered)
        scheduler.offerBuild(farEdit)
        scheduler.offerBuild(nearEdit)
        assertEquals(listOf(nearEdit), scheduler.select(setOf(nearEdit.key, farEdit.key)).builds)
    }

    @Test
    fun continuouslyPendingTopologyStillDrainsNearbyDiscoveryWithinRadius() {
        val scheduler = AccelerationBuildScheduler(maxBuildsPerFrame = 1)
        val nearby = listOf(packet(0), packet(2))
        (nearby + packet(3)).forEach(scheduler::offerBuild)
        for (expected in nearby) {
            val selected = scheduler.schedule(0, 0, 0, 2, emptySet(), emptySet(),
                { _, _ -> false }, Long.MAX_VALUE, epoch, topologyReady = false)
            assertEquals(listOf(expected), selected.builds)
            assertTrue(selected.retires.isEmpty())
            scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(expected.key, expected.revision, epoch)))
        }
        val selected = scheduler.schedule(0, 0, 0, 2, emptySet(), emptySet(),
            { _, _ -> false }, Long.MAX_VALUE, epoch, topologyReady = false)
        assertTrue(selected.builds.isEmpty())
        assertTrue(scheduler.hasPendingBuilds())
    }

    @Test
    fun smallBlasesUseTheFrameBudgetInsteadOfStoppingAtFour() {
        val scheduler = AccelerationBuildScheduler(maxBuildsPerFrame = 32, maxTrianglesPerFrame = 30_000)
        repeat(32) { scheduler.offerBuild(packet(it, triangles = 10)) }
        assertEquals(32, scheduler.select().builds.size)
        assertEquals(10, scheduler.select(bytes = 100).builds.size)

        val dense = AccelerationBuildScheduler(maxBuildsPerFrame = 32, maxTrianglesPerFrame = 30_000)
        repeat(32) { dense.offerBuild(packet(it, triangles = 2000)) }
        assertEquals(15, dense.select().builds.size)
    }

    @Test
    fun defaultBudgetSpreadsDenseBuildsWithoutLosingQueuedWork() {
        val scheduler = AccelerationBuildScheduler()
        repeat(30) { scheduler.offerBuild(packet(it, triangles = 8000)) }
        var completed = 0
        repeat(2) {
            val builds = scheduler.select().builds
            assertEquals(15, builds.size)
            scheduler.acknowledgeBuilds(builds.map { SectionAccelBuild(it.key, it.revision, epoch) })
            completed += builds.size
        }
        assertEquals(30, completed)
        assertFalse(scheduler.hasPendingBuilds())
    }

    @Test
    fun oversizedSectionBuildsAloneThenQueueProgresses() {
        val scheduler = AccelerationBuildScheduler()
        val large = packet(0, SceneAcceleration.MAX_BLAS_TRIANGLES_PER_FRAME + 1)
        val small = packet(1)
        scheduler.offerBuild(large)
        scheduler.offerBuild(small)
        assertEquals(listOf(large), scheduler.select().builds)
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(large.key, large.revision, epoch)))
        assertEquals(listOf(small), scheduler.select().builds)
    }

    @Test
    fun transientLimitStillAppliesIncludingTlasReservation() {
        val planner = AccelerationBuildPlanner(4, 30_000, 100)
        assertTrue(planner.reserveTransient(20))
        assertFalse(planner.admit(AccelerationBuildCost(30_001, 81, 0, 0, 0, 0, 0)))
        assertTrue(planner.admit(AccelerationBuildCost(30_001, 80, 0, 0, 0, 0, 0)))
        assertFalse(planner.admit(AccelerationBuildCost(1, 0, 0, 0, 0, 0, 0)))
    }

    @Test
    fun memoryBlockedSectionDoesNotBlockSmallerBuildsOrLoseItsPacket() {
        val scheduler = AccelerationBuildScheduler()
        val large = packet(0, bytes = 101)
        val small = packet(1, bytes = 10)
        scheduler.offerBuild(large)
        scheduler.offerBuild(small)
        assertEquals(listOf(small), scheduler.select(bytes = 100).builds)
        assertSame(large, scheduler.getPendingBuild(large.key))
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(small.key, small.revision, epoch)))
        assertEquals(listOf(large), scheduler.select(bytes = 101).builds)
    }

    @Test
    fun selectedBuildIsRetriedUntilCommitted() {
        val scheduler = AccelerationBuildScheduler()
        val input = packet(0)
        scheduler.offerBuild(input)
        repeat(3) { assertEquals(listOf(input), scheduler.select().builds) }
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(input.key, input.revision, epoch)))
        assertFalse(scheduler.hasPendingBuilds())
    }

    @Test
    fun emptyBuildIsAlsoRetriedUntilCommitted() {
        val scheduler = AccelerationBuildScheduler()
        val input = packet(0, triangles = 0)
        scheduler.offerBuild(input)
        repeat(2) { assertEquals(listOf(input), scheduler.select().builds) }
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(input.key, input.revision, epoch)))
        assertNull(scheduler.getPendingBuild(input.key))
    }

    @Test
    fun oldCommitDoesNotConsumeNewerSectionOrEpoch() {
        val scheduler = AccelerationBuildScheduler()
        val first = packet(0)
        val next = packet(0, revision = 2).copy(sourceRevision = Long.MIN_VALUE)
        scheduler.offerBuild(first)
        scheduler.select()
        assertTrue(scheduler.offerBuild(next))
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(first.key, first.revision, epoch)))
        assertSame(next, scheduler.getPendingBuild(next.key))
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(next.key, next.revision, epoch - 1)))
        assertSame(next, scheduler.getPendingBuild(next.key))
    }

    @Test
    fun explicitRetirementRetriesUntilCommitAndNewBuildCancelsIt() {
        val scheduler = AccelerationBuildScheduler()
        val input = packet(0)
        val residents = setOf(input.key)
        scheduler.offerRetire(input.key)
        repeat(2) { assertEquals(listOf(input.key), scheduler.select(residents).retires) }
        scheduler.acknowledgeRetires(listOf(input.key))
        assertFalse(scheduler.hasPendingRetires())
        scheduler.offerRetire(input.key)
        scheduler.offerBuild(input)
        assertTrue(scheduler.select(residents).retires.isEmpty())
    }

    @Test
    fun unreachableBuildSurvivesUntilReachabilityReturns() {
        val scheduler = AccelerationBuildScheduler()
        val input = packet(0)
        scheduler.offerBuild(input)
        assertTrue(scheduler.select(reachable = emptySet()).builds.isEmpty())
        assertNotNull(scheduler.getPendingBuild(input.key))
        assertEquals(listOf(input), scheduler.select(reachable = setOf(SectionPos.asLong(0, 0, 0))).builds)
    }

    @Test
    fun flyingBackIntoRangeCancelsUncommittedCulls() {
        val scheduler = AccelerationBuildScheduler(maxRetiresPerFrame = 1)
        val residents = setOf(packet(0).key, packet(1).key)
        val away = scheduler.schedule(100, 0, 0, 32, null, residents,
            { _, _ -> false }, Long.MAX_VALUE, epoch)
        assertEquals(1, away.retires.size)
        // Submission was deferred; neither the selected nor the queued remainder committed.
        assertTrue(scheduler.select(residents).retires.isEmpty())
        assertFalse(scheduler.hasPendingRetires())
    }

    @Test
    fun refreshedReachabilityCancelsUncommittedCullsAfterPendingFlood() {
        val scheduler = AccelerationBuildScheduler()
        val residents = setOf(packet(0).key)
        assertEquals(residents.toList(), scheduler.select(residents, emptySet()).retires)
        assertTrue(scheduler.schedule(0, 0, 0, 32, null, residents,
            { _, _ -> false }, Long.MAX_VALUE, epoch, topologyReady = false).retires.isEmpty())
        assertTrue(scheduler.select(residents, residents).retires.isEmpty())
        assertFalse(scheduler.hasPendingRetires())
        // A real unload must still retire even if the previous flood contained this section.
        scheduler.offerRetire(residents.first())
        assertEquals(residents.toList(), scheduler.select(residents, residents).retires)
    }

    @Test
    fun cullingResidentPreservesNewerPendingBuild() {
        val scheduler = AccelerationBuildScheduler()
        val input = packet(0, revision = 2)
        scheduler.offerBuild(input)
        assertEquals(listOf(input.key), scheduler.select(setOf(input.key), emptySet()).retires)
        scheduler.acknowledgeRetires(listOf(input.key))
        assertSame(input, scheduler.getPendingBuild(input.key))
        assertEquals(listOf(input), scheduler.select().builds)
    }

    @Test
    fun airWavefrontPrioritizesConnectedSectionsOverNearerOccludedSections() {
        val scheduler = AccelerationBuildScheduler()
        val camera = packet(0)
        val farConnected = packet(2)
        val nearOccluded = SectionBuildPacket(
            key = SectionPos.asLong(0, -1, 0), epoch = epoch,
            sectionX = 0, sectionY = -1, sectionZ = 0,
            accel = SectionAccelArrays.EMPTY,
            prepared = PreparedBlas(FloatArray(0), 10, intArrayOf(10)),
            sourceRevision = 1L, revision = 1,
            cost = AccelerationBuildCost(10, 10, 0, 0, 0, 0, 0),
        )
        scheduler.offerBuild(farConnected)
        scheduler.offerBuild(nearOccluded)
        scheduler.offerBuild(camera)

        val airDists = it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap().apply {
            put(camera.key, 0)
            put(farConnected.key, 2)
            put(nearOccluded.key, Int.MAX_VALUE)
            defaultReturnValue(Int.MAX_VALUE)
        }
        val schedule = scheduler.schedule(
            cameraSectionX = 0, cameraSectionY = 0, cameraSectionZ = 0,
            sectionRadius = 16, reachableSections = null, currentResidentKeys = emptySet(),
            isResidentUpToDate = { _, _ -> false }, availableTransientBytes = Long.MAX_VALUE,
            currentEpoch = epoch, airDistances = airDists,
        )

        assertEquals(listOf(camera, farConnected, nearOccluded), schedule.builds)
    }

    @Test
    fun largeStreamingBacklogDrainsWithBoundedInspectionDuringCameraChanges() {
        val scheduler = AccelerationBuildScheduler(maxBuildsPerFrame = 128, maxCandidateChecksPerFrame = 512)
        repeat(10_000) { scheduler.offerBuild(packet(it, triangles = 1)) }
        var inspected = 0
        var completed = 0
        var frames = 0
        while (scheduler.hasPendingBuilds() && frames < 100) {
            val before = inspected
            val schedule = scheduler.schedule(frames % 4, 0, 0, 20_000, null, emptySet(),
                { _, _ -> inspected++; false }, Long.MAX_VALUE, epoch)
            assertTrue(inspected - before <= 512, "selection must not scan the full backlog")
            assertTrue(scheduler.lastCandidateChecks <= 512)
            assertTrue(schedule.builds.isNotEmpty(), "camera changes must not stall catch-up")
            scheduler.acknowledgeBuilds(schedule.builds.map { SectionAccelBuild(it.key, it.revision, epoch) })
            completed += schedule.builds.size
            frames++
        }
        assertEquals(10_000, completed)
        assertTrue(frames <= 80, "available capacity should be used while draining the queue")
    }

    @Test
    fun blockedBacklogDoesNotPreventLaterSmallerBuildsFromProgressing() {
        val scheduler = AccelerationBuildScheduler(maxCandidateChecksPerFrame = 32)
        repeat(200) { scheduler.offerBuild(packet(it, bytes = 1000)) }
        val small = packet(201, bytes = 1)
        scheduler.offerBuild(small)
        var found = false
        repeat(20) {
            val schedule = scheduler.schedule(0, 0, 0, 300, null, emptySet(),
                { _, _ -> false }, 1L, epoch)
            if (small in schedule.builds) found = true
            assertTrue(scheduler.lastCandidateChecks <= 32)
        }
        assertTrue(found, "a blocked prefix must not starve later work")
    }

    @Test
    fun residentRetirementScanReachesTheTailDuringContinuousMovementAndTopologyChanges() {
        val scheduler = AccelerationBuildScheduler(maxCandidateChecksPerFrame = 32)
        val residents = (0 until 2000).mapTo(linkedSetOf()) { SectionPos.asLong(it, 0, 0) }
        val tail = residents.last()
        var found = false
        repeat(100) { frame ->
            val selected = scheduler.schedule(frame % 4, 0, 0, 32, emptySet(), residents.toSet(),
                { _, _ -> false }, Long.MAX_VALUE, epoch, topologyReady = frame % 2 == 0)
            if (tail in selected.retires) found = true
            scheduler.acknowledgeRetires(selected.retires)
        }
        assertTrue(found, "visibility changes must not continually restart the resident scan")
    }

    @Test
    fun pendingTopologyStillRetiresSectionsOutsideTheHorizontalHorizon() {
        val scheduler = AccelerationBuildScheduler()
        val near = SectionPos.asLong(0, 0, 0)
        val distant = SectionPos.asLong(100, 0, 0)
        val selected = scheduler.schedule(0, 0, 0, 32, emptySet(), setOf(near, distant),
            { _, _ -> false }, Long.MAX_VALUE, epoch, topologyReady = false)
        assertEquals(listOf(distant), selected.retires)
    }
}

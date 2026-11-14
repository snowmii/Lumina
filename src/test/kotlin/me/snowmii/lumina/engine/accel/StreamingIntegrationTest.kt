package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.streaming.RadialColumnScan
import me.snowmii.lumina.engine.accel.streaming.blockEditSections
import me.snowmii.lumina.engine.accel.streaming.scanEnteringColumns
import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private fun oneTriangle() = PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI).also {
    it[3] = 2f
    it[7] = 3f
}, intArrayOf(PackedTriangles.META_OPAQUE))

class StreamingIntegrationTest {
    private fun packet(x: Int, triangles: Int, bytes: Long = 0L) = SectionBuildPacket(
        key = SectionPos.asLong(x, 0, 0), epoch = 1L, sectionX = x, sectionY = 0, sectionZ = 0,
        accel = SectionAccelArrays.EMPTY,
        prepared = PreparedBlas(FloatArray(0), triangles, intArrayOf(triangles)),
        sourceRevision = 1L, revision = 1,
        cost = AccelerationBuildCost(triangles, bytes, 0L, 0L, 0L, 0L, 0L),
    )

    @Test
    fun schedulerChargesOnlyCommittedWorkAndBoundsStagingSeparately() {
        val scheduler = AccelerationBuildScheduler(maxWorkUnitsPerFrame = 4_000, maxStagingBytesPerFrame = 100)
        val oversized = packet(0, 10_000)
        val blocked = packet(1, 1, 101)
        scheduler.offerBuild(oversized)
        scheduler.offerBuild(blocked)
        fun select() = scheduler.schedule(0, 0, 0, 32, null, emptySet(),
            { _, _ -> false }, Long.MAX_VALUE, 1L).builds
        repeat(3) { assertEquals(listOf(oversized), select()) }
        scheduler.acknowledgeBuilds(listOf(SectionAccelBuild(oversized.key, 1, 1L)))
        for (x in 2..5) scheduler.offerBuild(packet(x, 1_000))
        assertEquals(1, select().size)
        assertNotNull(scheduler.getPendingBuild(blocked.key))
    }

    @Test
    fun unchangedProductionSchedulerReturnsSameEmptyScheduleWithoutAllocations() {
        val scheduler = AccelerationBuildScheduler()
        val residents = setOf(SectionPos.asLong(0, 0, 0))
        val upToDate: (Long, Int) -> Boolean = { _, _ -> true }
        fun select() = scheduler.schedule(0, 0, 0, 32, null, residents, upToDate, Long.MAX_VALUE, 1L)
        repeat(20_000) { assertSame(FrameSchedule.EMPTY, select()) }
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
        if (!bean.isThreadAllocatedMemorySupported) return
        bean.isThreadAllocatedMemoryEnabled = true
        val thread = Thread.currentThread().threadId()
        val before = bean.getThreadAllocatedBytes(thread)
        repeat(10_000) { select() }
        val allocated = bean.getThreadAllocatedBytes(thread) - before
        assertEquals(0L, allocated)
    }

    @Test
    fun oneColumnMovesVisitOnlyEnteringColumnsIncludingNegativeDiagonal() {
        val radius = 32
        for (dx in -1..1) for (dz in -1..1) {
            val actual = ArrayList<Pair<Int, Int>>()
            scanEnteringColumns(-5, -7, -5 + dx, -7 + dz, radius) { x, z -> actual += x to z }
            val expected = HashSet<Pair<Int, Int>>()
            for (x in -5 + dx - radius..-5 + dx + radius) for (z in -7 + dz - radius..-7 + dz + radius) {
                if (kotlin.math.abs(x + 5) > radius || kotlin.math.abs(z + 7) > radius) expected += x to z
            }
            assertEquals(expected, actual.toSet())
            assertEquals(expected.size, actual.size)
            assertTrue(actual.size <= 4 * radius + 1)
        }
    }

    @Test
    fun radialFallbackDrainsFixedSlicesNearToFarWithoutDuplicates() {
        val scan = RadialColumnScan()
        scan.reset(5, -2, 3)
        val columns = ArrayList<Pair<Int, Int>>()
        repeat(7) {
            val before = columns.size
            scan.drain(8) { x, z -> columns += x to z }
            assertTrue(columns.size - before <= 8)
        }
        assertEquals(49, columns.size)
        assertEquals(49, columns.toSet().size)
        assertEquals(5 to -2, columns.first())
        assertTrue(columns.zipWithNext().all { (a, b) ->
            maxOf(kotlin.math.abs(a.first - 5), kotlin.math.abs(a.second + 2)) <=
                maxOf(kotlin.math.abs(b.first - 5), kotlin.math.abs(b.second + 2))
        })
    }

    @Test
    fun boundaryCaptureWaitsForAllNeighborsAndSupersedesOlderCompilation() {
        val scene = HardwareRayScene()
        val positions = blockEditSections(15, 15, -1).map(SectionPos::of)
        assertEquals(4, positions.size)
        val epoch = GeometryStore.epoch()
        fun capture(source: Long, connectivity: Long = 0L) = SectionCapture(
            epoch, connectivity, oneTriangle(),
            CanonicalCapture(epoch, source),
        )
        for (pos in positions) {
            scene.markCaptureStarted(pos.asLong(), 1)
            scene.capture(pos, capture(1))
        }
        val original = positions.map { assertNotNull(scene.buildScheduler.getPendingBuild(it.asLong())) }
        scene.markBlockChanged(BlockPos(15, 15, -1))
        fun select() = scene.buildScheduler.schedule(0, 0, 0, 32, null, emptySet(),
            { _, _ -> false }, Long.MAX_VALUE, epoch)
        assertTrue(select().builds.isEmpty())
        for (pos in positions) scene.markCaptureStarted(pos.asLong(), 3)
        scene.capture(positions[0], capture(2, 1L))
        assertSame(original[0], scene.buildScheduler.getPendingBuild(positions[0].asLong()))
        for (pos in positions.dropLast(1)) scene.capture(pos, capture(3, 1L))
        assertTrue(select().builds.isEmpty())
        scene.capture(positions.last(), capture(3, 1L))
        val published = select().builds
        assertEquals(4, published.size)
        assertEquals(1, published.map { it.publicationBatch }.distinct().size)
        assertTrue(published.all { it.publicationBatch != 0L && it.publicationBatchSize == 4 })
        scene.close()
    }

    @Test
    fun supersedingOneMemberCarriesUnpublishedNeighborsIntoSuccessorBatch() {
        val scene = HardwareRayScene()
        val epoch = GeometryStore.epoch()
        val target = SectionPos.of(0, 0, 0)
        val neighbor = SectionPos.of(1, 0, 0)
        fun publish(pos: SectionPos, source: Long) {
            scene.markCaptureStarted(pos.asLong(), source)
            scene.capture(pos, SectionCapture(epoch, 0L, oneTriangle(),
                CanonicalCapture(epoch, source)))
        }
        publish(target, 1)
        publish(neighbor, 1)
        scene.markBlockChanged(BlockPos(15, 8, 8))
        publish(target, 2)
        publish(neighbor, 2)
        val firstBatch = assertNotNull(scene.buildScheduler.getPendingBuild(target.asLong())).publicationBatch
        scene.markBlockChanged(BlockPos(8, 8, 8))
        publish(target, 3)
        val updated = assertNotNull(scene.buildScheduler.getPendingBuild(target.asLong()))
        val retained = assertNotNull(scene.buildScheduler.getPendingBuild(neighbor.asLong()))
        assertTrue(updated.publicationBatch > firstBatch)
        assertEquals(updated.publicationBatch, retained.publicationBatch)
        assertEquals(2, updated.publicationBatchSize)
        scene.close()
    }

    @Test
    fun boundaryEditCanPublishWhenOnlyOneMemberIsReachableOrStillCached() {
        HardwareRayScene().use { scene ->
            val epoch = GeometryStore.epoch()
            val target = SectionPos.of(0, 0, 0)
            val neighbor = SectionPos.of(1, 0, 0)
            val positions = listOf(target, neighbor)
            fun publish(source: Long) {
                for (pos in positions) {
                    scene.markCaptureStarted(pos.asLong(), source)
                    scene.capture(pos, SectionCapture(epoch, 0L, oneTriangle(),
                        CanonicalCapture(epoch, source)))
                }
            }
            fun select(reachable: Set<Long>) = scene.buildScheduler.schedule(0, 0, 0, 32, reachable, emptySet(),
                { _, _ -> false }, Long.MAX_VALUE, epoch).builds

            publish(1)
            scene.markBlockChanged(BlockPos(15, 8, 8))
            publish(2)
            assertTrue(select(emptySet()).isEmpty())
            val reachable = setOf(target.asLong())
            val both = select(reachable)
            assertEquals(positions.map { it.asLong() }.toSet(), both.map { it.key }.toSet())
            assertTrue(both.all { it.publicationBatchSize == 2 })

            scene.evictOutsideKeepRange(0, 0, 0)
            assertNull(scene.buildScheduler.getPendingBuild(neighbor.asLong()))
            val survivor = select(reachable).single()
            assertEquals(target.asLong(), survivor.key)
            assertEquals(1, survivor.publicationBatchSize)
        }
    }
}

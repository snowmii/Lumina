package me.snowmii.lumina.engine.accel

import com.sun.management.ThreadMXBean
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.level.EmptyBlockGetter
import java.lang.management.ManagementFactory
import java.util.ArrayDeque
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReachabilityTrackerTest {

    private fun domain(
        radius: Int = 2,
        worldSections: IntRange = -1..1,
        cameraX: Int = 0,
        cameraZ: Int = 0,
        loaded: (Int, Int) -> Boolean = { _, _ -> true },
    ) = LoadedSectionDomain(cameraX, cameraZ, radius, worldSections, loaded)

    private fun referenceBfs(
        domain: LoadedSectionDomain,
        root: ReachRoot,
        index: SectionConnectivityIndex,
    ): Pair<Set<Long>, Map<Long, Int>> {
        val reached = HashSet<Long>()
        val hops = HashMap<Long, Int>()
        val faces = HashMap<Long, Int>()

        data class QueueState(val key: Long, val exits: Int, val hop: Int)
        val q = ArrayDeque<QueueState>()

        when (root) {
            is ReachRoot.Camera -> {
                if (domain.contains(root.key)) {
                    reached.add(root.key)
                    hops[root.key] = 0
                    faces[root.key] = root.exits and 0x3F
                    val sx = SectionPos.x(root.key)
                    val sy = SectionPos.y(root.key)
                    val sz = SectionPos.z(root.key)
                    for (dir in Direction.entries) {
                        if ((root.exits and (1 shl dir.ordinal)) != 0) {
                            val nKey = SectionPos.asLong(sx + dir.stepX, sy + dir.stepY, sz + dir.stepZ)
                            if (domain.contains(nKey)) {
                                reached.add(nKey)
                                hops.putIfAbsent(nKey, 1)
                                val conn = index.connectivity(nKey)
                                val nextExits = ((conn ushr (dir.opposite.ordinal * 6)) and 0x3FL).toInt()
                                if (nextExits != 0) {
                                    faces[nKey] = nextExits
                                    q.add(QueueState(nKey, nextExits, 1))
                                }
                            }
                        }
                    }
                }
            }
            is ReachRoot.Sky -> {
                for (col in 0 until domain.width * domain.width) {
                    if (domain.columnLoaded(col)) {
                        val cx = domain.minX + col % domain.width
                        val cz = domain.minZ + col / domain.width
                        val topKey = SectionPos.asLong(cx, domain.maxWorldSectionY, cz)
                        reached.add(topKey)
                        hops.putIfAbsent(topKey, 1)
                        val conn = index.connectivity(topKey)
                        val nextExits = ((conn ushr (Direction.UP.ordinal * 6)) and 0x3FL).toInt()
                        if (nextExits != 0) {
                            faces[topKey] = nextExits
                            q.add(QueueState(topKey, nextExits, 1))
                        }
                    }
                }
            }
            is ReachRoot.Void -> {
                for (col in 0 until domain.width * domain.width) {
                    if (domain.columnLoaded(col)) {
                        val cx = domain.minX + col % domain.width
                        val cz = domain.minZ + col / domain.width
                        val botKey = SectionPos.asLong(cx, domain.minWorldSectionY, cz)
                        reached.add(botKey)
                        hops.putIfAbsent(botKey, 1)
                        val conn = index.connectivity(botKey)
                        val nextExits = ((conn ushr (Direction.DOWN.ordinal * 6)) and 0x3FL).toInt()
                        if (nextExits != 0) {
                            faces[botKey] = nextExits
                            q.add(QueueState(botKey, nextExits, 1))
                        }
                    }
                }
            }
        }

        while (q.isNotEmpty()) {
            val curr = q.removeFirst()
            val sx = SectionPos.x(curr.key)
            val sy = SectionPos.y(curr.key)
            val sz = SectionPos.z(curr.key)
            val nextHop = curr.hop + 1

            for (dir in Direction.entries) {
                if ((curr.exits and (1 shl dir.ordinal)) != 0) {
                    val nKey = SectionPos.asLong(sx + dir.stepX, sy + dir.stepY, sz + dir.stepZ)
                    if (domain.contains(nKey)) {
                        val alreadyProp = faces.getOrDefault(nKey, 0)
                        if (alreadyProp != 0x3F) {
                            reached.add(nKey)
                            hops.putIfAbsent(nKey, nextHop)
                            val conn = index.connectivity(nKey)
                            val outExits = ((conn ushr (dir.opposite.ordinal * 6)) and 0x3FL).toInt()
                            val newExits = outExits and alreadyProp.inv()
                            if (newExits != 0) {
                                faces[nKey] = alreadyProp or newExits
                                q.add(QueueState(nKey, newExits, nextHop))
                            }
                        }
                    }
                }
            }
        }

        return Pair(reached, hops)
    }

    private fun runPassToCompletion(
        tracker: ReachabilityTracker,
        domain: LoadedSectionDomain,
        root: ReachRoot,
        index: SectionConnectivityIndex,
    ): ReachabilityResult {
        val pass = tracker.start(domain, root, index.relevantVersion, index)
        while (!pass.step(index, deadlineNanos = Long.MAX_VALUE) { 0L }) {
            // keep stepping until finished
        }
        return pass.finish()
    }

    @Test
    fun openSpacePropagatesToAllConnectedSectionsInDomain() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        val d = domain(radius = 1)
        val cameraKey = SectionPos.asLong(0, 0, 0)

        val result = runPassToCompletion(tracker, d, ReachRoot.Camera(cameraKey, 0x3F), index)

        assertTrue(cameraKey in result.sections)
        assertEquals(0, result.distance(cameraKey))

        for (dir in Direction.entries) {
            val neighborKey = SectionPos.asLong(dir.stepX, dir.stepY, dir.stepZ)
            assertTrue(neighborKey in result.sections, "Neighbor in $dir should be reachable")
            assertEquals(1, result.distance(neighborKey))
        }
    }

    @Test
    fun cameraExitMaskRestrictsInitialFlood() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        val d = domain(radius = 2)
        val cameraKey = SectionPos.asLong(0, 0, 0)

        // East-West tunnel
        val westFace = Direction.WEST.ordinal
        val eastFace = Direction.EAST.ordinal
        val tunnelX = (1L shl (westFace * 6 + eastFace)) or (1L shl (eastFace * 6 + westFace))

        for (x in -2..2) {
            index.put(SectionPos.asLong(x, 0, 0), tunnelX)
        }

        val eastMask = 1 shl Direction.EAST.ordinal
        val result = runPassToCompletion(tracker, d, ReachRoot.Camera(cameraKey, eastMask), index)

        val eastKey = SectionPos.asLong(1, 0, 0)
        val farEastKey = SectionPos.asLong(2, 0, 0)
        val westKey = SectionPos.asLong(-1, 0, 0)
        val farWestKey = SectionPos.asLong(-2, 0, 0)

        assertTrue(eastKey in result.sections)
        assertEquals(1, result.distance(eastKey))

        assertTrue(farEastKey in result.sections)
        assertEquals(2, result.distance(farEastKey))

        assertFalse(westKey in result.sections, "West key should not be reached when camera only exits East")
        assertFalse(farWestKey in result.sections, "Far west should not be reached when camera only exits East")
    }

    @Test
    fun sealedSectionBlocksPropagation() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        val d = domain(radius = 3)
        val cameraKey = SectionPos.asLong(0, 0, 0)
        val middleKey = SectionPos.asLong(1, 0, 0)
        val farKey = SectionPos.asLong(2, 0, 0)
        val beyondKey = SectionPos.asLong(3, 0, 0)

        // Middle section is completely solid (0 connectivity)
        index.put(middleKey, 0L)

        val result = runPassToCompletion(tracker, d, ReachRoot.Camera(cameraKey, 1 shl Direction.EAST.ordinal), index)

        assertTrue(cameraKey in result.sections)
        assertTrue(middleKey in result.sections, "Middle section is in 1-layer shell")

        assertFalse(farKey in result.sections, "Far key should be blocked by sealed middle section")
        assertFalse(beyondKey in result.sections, "Beyond key should be blocked by sealed middle section")
    }

    @Test
    fun oneLayerSolidShellIncludesAdjacentWalls() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        val d = domain(radius = 1)
        val cameraKey = SectionPos.asLong(0, 0, 0)

        // All neighbors solid stone (0 connectivity)
        for (dir in Direction.entries) {
            index.put(SectionPos.asLong(dir.stepX, dir.stepY, dir.stepZ), 0L)
        }

        val result = runPassToCompletion(tracker, d, ReachRoot.Camera(cameraKey, 0x3F), index)

        assertEquals(0, result.distance(cameraKey))

        for (dir in Direction.entries) {
            val neighborKey = SectionPos.asLong(dir.stepX, dir.stepY, dir.stepZ)
            assertTrue(neighborKey in result.sections, "Shell neighbor in $dir should be included")
            assertEquals(1, result.distance(neighborKey))
        }

        val diagonalKey = SectionPos.asLong(1, 1, 0)
        assertFalse(diagonalKey in result.sections, "Diagonal corner should not be in 1-layer shell")
    }

    @Test
    fun oracleEquivalenceAcrossRandomConnectivityFields() {
        val rng = Random(42)
        val testConfigs = listOf(
            Triple(1, -1..1, 100),
            Triple(4, -2..2, 100),
            Triple(8, -4..4, 100),
            Triple(16, -2..2, 100),
            Triple(32, -1..1, 100),
        )

        var totalRuns = 0
        for ((rad, yRange, count) in testConfigs) {
            val d = domain(radius = rad, worldSections = yRange)
            val index = SectionConnectivityIndex()
            index.focus(d)

            for (run in 0 until count) {
                totalRuns++
                val tracker = ReachabilityTracker()

                // Populate some random connectivity
                val numCustom = rng.nextInt(5, 25)
                for (i in 0 until numCustom) {
                    val rx = rng.nextInt(d.minX, d.minX + d.width)
                    val ry = rng.nextInt(d.minWorldSectionY, d.maxWorldSectionY + 1)
                    val rz = rng.nextInt(d.minZ, d.minZ + d.width)
                    val conn = if (rng.nextBoolean()) 0L else rng.nextLong() and FULL_FACE_CONNECTIVITY
                    index.put(SectionPos.asLong(rx, ry, rz), conn)
                }

                val camKey = SectionPos.asLong(0, 0, 0)
                val exits = rng.nextInt(1, 64)
                val root = ReachRoot.Camera(camKey, exits)

                val (oracleSections, oracleDistances) = referenceBfs(d, root, index)

                // Run sliced pass with tiny budget (e.g. 1 nanos deadline forces early yield every 64 states)
                val pass = tracker.start(d, root, index.relevantVersion, index)
                var iterations = 0
                while (!pass.step(index, deadlineNanos = 0L) { System.nanoTime() }) {
                    iterations++
                }
                val trackerResult = pass.finish()

                assertEquals(oracleSections, trackerResult.sections, "Run $totalRuns (rad $rad): Section sets must match oracle")
                for (key in oracleSections) {
                    assertEquals(oracleDistances[key], trackerResult.distance(key), "Run $totalRuns: Distances must match oracle for section $key")
                }

                index.clear()
            }
        }
        assertEquals(500, totalRuns)
    }

    @Test
    fun exactContinuityReportsReadyAcrossSectionCrossings() {
        var mockTimeNanos = 1_000_000L
        val tracker = ReachabilityTracker(clock = { mockTimeNanos })
        val index = SectionConnectivityIndex()
        val dummyLevel = EmptyBlockGetter.INSTANCE

        var currentCamKey = SectionPos.asLong(0, 0, 0)
        var d = domain(radius = 4, cameraX = 0, cameraZ = 0)
        index.focus(d)

        // Initial view computes pass and finishes
        val initial = tracker.view(dummyLevel, 0.0, 0.0, 0.0, currentCamKey, d, index)
        assertNotNull(initial, "Initial view must be ready")

        // 1,000 connected section crossings along X and Z
        var curX = 0
        var curZ = 0
        for (step in 1..1000) {
            mockTimeNanos += 1_000_000L
            if (step % 2 == 0) curX++ else curZ++
            currentCamKey = SectionPos.asLong(curX, 0, curZ)
            d = domain(radius = 4, cameraX = curX, cameraZ = curZ)

            val view = tracker.view(dummyLevel, curX * 16.0 + 8.0, 8.0, curZ * 16.0 + 8.0, currentCamKey, d, index)
            assertNotNull(view, "Crossing $step must report topologyReady via face continuity")
        }

        // Teleport to disconnected underground sealed cave
        val sealedKey = SectionPos.asLong(1000, 0, 1000)
        val sealedDomain = domain(radius = 4, cameraX = 1000, cameraZ = 1000)
        // Sealed section has 0 connectivity with outside
        index.put(sealedKey, 0L)

        // Force slice budget to expire immediately so pass cannot finish in one step
        var clockCallCount = 0
        val sliceTracker = ReachabilityTracker(
            clock = {
                clockCallCount++
                if (clockCallCount > 1) Long.MAX_VALUE else 0L
            },
            sliceNanos = 10L,
        )

        // Establish initial state
        sliceTracker.view(dummyLevel, 0.0, 0.0, 0.0, SectionPos.asLong(0, 0, 0), domain(radius = 4), index)

        // Teleport into disconnected component
        clockCallCount = 0
        val teleportResult = sliceTracker.view(dummyLevel, 1000 * 16.0 + 8.0, 8.0, 1000 * 16.0 + 8.0, sealedKey, sealedDomain, index)
        assertNull(teleportResult, "Teleport to disconnected component must report not-ready while pass is in-flight")
    }

    @Test
    fun livenessUnderChurnDoesNotStarvePasses() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        val d = domain(radius = 4)
        index.focus(d)
        val dummyLevel = EmptyBlockGetter.INSTANCE
        val camKey = SectionPos.asLong(0, 0, 0)

        // Start pass
        val pass = tracker.start(d, ReachRoot.Camera(camKey, 0x3F), index.relevantVersion, index)

        // Step pass while mutating in-domain connectivity at each step
        var stepCount = 0
        val clock = { System.nanoTime() }
        while (!pass.step(index, deadlineNanos = 0L, clock)) {
            stepCount++
            // In-domain mutation
            index.put(SectionPos.asLong(1, 0, 0), if (stepCount % 2 == 0) 0L else FULL_FACE_CONNECTIVITY)
        }

        assertTrue(stepCount > 0, "Pass must make progress across chunks despite input churn")
        val finished = pass.finish()
        assertNotNull(finished)

        // Once mutations stop, new pass equals oracle
        index.put(SectionPos.asLong(1, 0, 0), 0L)
        val finalResult = runPassToCompletion(tracker, d, ReachRoot.Camera(camKey, 0x3F), index)
        val (oracleSections, oracleDists) = referenceBfs(d, ReachRoot.Camera(camKey, 0x3F), index)
        assertEquals(oracleSections, finalResult.sections)
        for (k in oracleSections) {
            assertEquals(oracleDists[k], finalResult.distance(k))
        }
    }

    @Test
    fun dirtyFilteringIgnoresChangesOutsideDomainBox() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        val d = domain(radius = 2, cameraX = 0, cameraZ = 0)
        index.focus(d)
        val dummyLevel = EmptyBlockGetter.INSTANCE
        val camKey = SectionPos.asLong(0, 0, 0)

        // Initial view finishes pass
        val initial = tracker.view(dummyLevel, 0.0, 0.0, 0.0, camKey, d, index)
        assertNotNull(initial)
        assertNull(tracker.pass, "Pass should be null after completion")

        // Publish outside domain box (e.g. X=10, Z=10)
        index.put(SectionPos.asLong(10, 0, 10), 0L)
        tracker.view(dummyLevel, 0.0, 0.0, 0.0, camKey, d, index)
        assertNull(tracker.pass, "Publish outside domain box must not start a pass")

        // Eviction outside domain box
        index.remove(SectionPos.asLong(10, 0, 10))
        tracker.view(dummyLevel, 0.0, 0.0, 0.0, camKey, d, index)
        assertNull(tracker.pass, "Eviction outside domain box must not start a pass")

        // No-op republish inside domain box (FULL on absent key)
        index.put(SectionPos.asLong(1, 0, 1), FULL_FACE_CONNECTIVITY)
        tracker.view(dummyLevel, 0.0, 0.0, 0.0, camKey, d, index)
        assertNull(tracker.pass, "No-op republish must not start a pass")
    }

    @Test
    fun zeroAllocationDuringInFlightPassSteps() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        // Radius 32 domain
        val d = domain(radius = 32, worldSections = -2..2)
        index.focus(d)
        val camKey = SectionPos.asLong(0, 0, 0)

        val pass = tracker.start(d, ReachRoot.Camera(camKey, 0x3F), index.relevantVersion, index)

        val threadMx = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val threadId = Thread.currentThread().threadId()
        val clock = { 0L }

        // Step one chunk to warmup
        pass.step(index, deadlineNanos = 0L, clock)

        var totalAllocated = 0L
        var steps = 0

        while (true) {
            val before = threadMx.getThreadAllocatedBytes(threadId)
            val done = pass.step(index, deadlineNanos = 0L, clock)
            val after = threadMx.getThreadAllocatedBytes(threadId)
            totalAllocated += (after - before)
            steps++
            if (done) break
        }

        assertTrue(steps > 5, "Radius 32 should take multiple steps with 0ns deadline")
        assertEquals(0L, totalAllocated, "Stepping an in-flight pass must produce exactly zero byte allocations")
    }

    @Test
    fun skyRootReachesSurfaceAndCullsSealedCaves() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        // World sections Y: 0..4 (maxWorldSectionY = 4)
        val d = domain(radius = 2, worldSections = 0..4)
        index.focus(d)

        val surfaceKey = SectionPos.asLong(0, 3, 0)
        val sealedCaveKey = SectionPos.asLong(0, 1, 0)
        val wallKey = SectionPos.asLong(0, 2, 0)

        // Seal the entire layer Y=2 between surface and cave with solid stone (connectivity 0L)
        for (x in -2..2) {
            for (z in -2..2) {
                index.put(SectionPos.asLong(x, 2, z), 0L)
            }
        }

        // Cave section Y=1 has open internal connectivity
        index.put(sealedCaveKey, FULL_FACE_CONNECTIVITY)

        // Camera flying high in the SKY at Y=5 (above maxWorldSectionY = 4)
        val skyRoot = tracker.pocket.rootFor(EmptyBlockGetter.INSTANCE, 0.0, 100.0, 0.0, SectionPos.asLong(0, 5, 0), d)
        assertEquals(ReachRoot.Sky, skyRoot)

        val result = runPassToCompletion(tracker, d, skyRoot, index)

        val topKey = SectionPos.asLong(0, 4, 0)
        assertTrue(topKey in result.sections, "Top section must be reachable from Sky")
        assertTrue(surfaceKey in result.sections, "Surface section must be reachable from Sky")
        assertTrue(wallKey in result.sections, "Wall section is in 1-layer shell")

        assertFalse(sealedCaveKey in result.sections, "Sealed underground cave must stay culled when flying above build height")
    }

    @Test
    fun packingRegressionSupportsRadius32AndTallWorlds() {
        val tracker = ReachabilityTracker()
        val index = SectionConnectivityIndex()
        // Radius 32 gives width 65. World height: -128..125 = 254 sections = 4064 blocks.
        val d = domain(radius = 32, worldSections = -128..125)
        index.focus(d)

        val camKey = SectionPos.asLong(0, 0, 0)
        val result = runPassToCompletion(tracker, d, ReachRoot.Camera(camKey, 0x3F), index)

        // Check far corners
        val farCornerMax = SectionPos.asLong(32, 125, 32)
        val farCornerMin = SectionPos.asLong(-32, -128, -32)

        assertTrue(camKey in result.sections)
        assertEquals(0, result.distance(camKey))

        assertTrue(farCornerMax in result.sections, "Radius 32 max corner must be reached without packing overflow")
        assertTrue(farCornerMin in result.sections, "Radius 32 min corner must be reached without packing overflow")

        assertTrue(result.distance(farCornerMax) > 0)
        assertTrue(result.distance(farCornerMin) > 0)
    }
}

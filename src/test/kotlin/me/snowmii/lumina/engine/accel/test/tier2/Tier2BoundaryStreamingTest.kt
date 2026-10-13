package me.snowmii.lumina.engine.accel.test.tier2

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier2BoundaryStreamingTest {

    // --- Feature 14 Boundaries (5 tests) ---

    @Test
    fun f14_bva_zeroTrianglesZeroStagingBytesCost() {
        val chunk = PreparedBlasCandidate(1L, triangleCount = 0, stagingBytes = 0)
        assertEquals(100, chunk.computeWorkCost())
    }

    @Test
    fun f14_bva_extreme50000TrianglesCost() {
        val chunk = PreparedBlasCandidate(2L, triangleCount = 50_000, stagingBytes = 0)
        assertEquals(100 + 50_000, chunk.computeWorkCost())
    }

    @Test
    fun f14_bva_extreme10MbStagingBytesCost() {
        val tenMb = 10 * 1024 * 1024 // 10,485,760 bytes -> 104,857 units
        val chunk = PreparedBlasCandidate(3L, triangleCount = 0, stagingBytes = tenMb)
        assertEquals(100 + (tenMb * 0.01).toInt(), chunk.computeWorkCost())
    }

    @Test
    fun f14_bva_singleTriangleBoundaryCost() {
        val chunk = PreparedBlasCandidate(4L, triangleCount = 1, stagingBytes = 99)
        // 100 + 1 + 0 = 101
        assertEquals(101, chunk.computeWorkCost())
    }

    @Test
    fun f14_bva_combinedComplexAndStagingCost() {
        val chunk = PreparedBlasCandidate(5L, triangleCount = 20_000, stagingBytes = 2_000_000)
        // 100 + 20_000 + 20_000 = 40_100
        assertEquals(40_100, chunk.computeWorkCost())
    }

    // --- Feature 15 Boundaries (5 tests) ---

    @Test
    fun f15_bva_exactBudgetSaturation10000Units() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        // 10 chunks of 1000 units each (900 triangles + 100 base) = 10_000 total
        val candidates = List(10) { PreparedBlasCandidate(it.toLong(), 900, 0) }
        val admitted = scheduler.admit(candidates, frameTimeDeficitNanos = 0)
        assertEquals(10, admitted.size)
        assertEquals(0, scheduler.admissionDebtWorkUnits)
    }

    @Test
    fun f15_bva_candidateCostJustExceedingBudgetStopsIntake() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        // First chunk costs 9,500 units, second chunk costs 600 units (9500 + 600 = 10100 > 10000)
        val c1 = PreparedBlasCandidate(1L, 9400, 0)
        val c2 = PreparedBlasCandidate(2L, 500, 0)
        val admitted = scheduler.admit(listOf(c1, c2), frameTimeDeficitNanos = 0)
        assertEquals(1, admitted.size)
        assertEquals(1L, admitted[0].sectionKey)
    }

    @Test
    fun f15_bva_hugeDeficitClampsAllowanceToMinimum2000Units() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        // Deficit of 500ms -> allowance is max(2000, 5000) = 5000
        // If maxWorkUnitsPerFrame was 3000, deficit allowance would clamp to 2000
        val lowScheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 3_000)
        val c1 = PreparedBlasCandidate(1L, 1800, 0) // cost 1900 <= 2000
        val c2 = PreparedBlasCandidate(2L, 500, 0)  // 1900 + 600 = 2500 > 2000
        val admitted = lowScheduler.admit(listOf(c1, c2), frameTimeDeficitNanos = 500_000_000L)
        assertEquals(1, admitted.size)
    }

    @Test
    fun f15_bva_emptyCandidatesListReturnsEmpty() {
        val scheduler = WorkBudgetedStreamingScheduler()
        val admitted = scheduler.admit(emptyList(), frameTimeDeficitNanos = 0)
        assertTrue(admitted.isEmpty())
    }

    @Test
    fun f15_bva_allCandidatesUrgentClampsToMaxUrgentSections() {
        val scheduler = WorkBudgetedStreamingScheduler(maxUrgentSectionsPerFrame = 3)
        val candidates = List(10) {
            PreparedBlasCandidate(it.toLong(), triangleCount = 50, stagingBytes = 0, isCameraFacingUrgent = true)
        }
        val admitted = scheduler.admit(candidates, frameTimeDeficitNanos = 0)
        assertEquals(3, admitted.size)
    }

    // --- Feature 16 Boundaries (5 tests) ---

    @Test
    fun f16_bva_radiusZeroPerimeterReturnsCameraCoordOnly() {
        val shell = PerimeterScanner.scanPerimeterShell(5, 10, radius = 0)
        assertEquals(1, shell.size)
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(5, 10)))
    }

    @Test
    fun f16_bva_radiusOnePerimeterContains8Coords() {
        val shell = PerimeterScanner.scanPerimeterShell(0, 0, radius = 1)
        assertEquals(8, shell.size)
        // Check corners
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(-1, -1)))
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(-1, 1)))
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(1, -1)))
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(1, 1)))
    }

    @Test
    fun f16_bva_largeRadius64PerimeterContains512Coords() {
        val shell = PerimeterScanner.scanPerimeterShell(0, 0, radius = 64)
        assertEquals(8 * 64, shell.size)
    }

    @Test
    fun f16_bva_zeroMovementStepClassifiedAsSmallMovement() {
        assertTrue(PerimeterScanner.isSmallMovement(0, 0))
    }

    @Test
    fun f16_bva_teleportStepClassifiedAsLargeMovement() {
        assertFalse(PerimeterScanner.isSmallMovement(10, 0))
        assertFalse(PerimeterScanner.isSmallMovement(0, 100))
        assertFalse(PerimeterScanner.isSmallMovement(2, 2))
    }

    // --- Feature 17 Boundaries (5 tests) ---

    @Test
    fun f17_bva_batchWithZeroNeighborsAllowed() {
        val target = PreparedBlasCandidate(10L, 10, 10)
        val batch = BlockUpdateBatch(
            targetSectionKey = 10L,
            neighborSectionKeys = emptyList(),
            targetBlas = target,
            neighborBlases = emptyList(),
            publicationToken = 1L
        )
        assertEquals(1, batch.allBlases.size)
    }

    @Test
    fun f17_bva_batchWithMaxThreeNeighborsAllowed() {
        val target = PreparedBlasCandidate(10L, 10, 10)
        val neighbors = List(3) { PreparedBlasCandidate(11L + it, 10, 10) }
        val batch = BlockUpdateBatch(
            targetSectionKey = 10L,
            neighborSectionKeys = neighbors.map { it.sectionKey },
            targetBlas = target,
            neighborBlases = neighbors,
            publicationToken = 1L
        )
        assertEquals(4, batch.allBlases.size)
    }

    @Test
    fun f17_bva_batchWithFourNeighborsThrows() {
        val target = PreparedBlasCandidate(10L, 10, 10)
        val neighbors = List(4) { PreparedBlasCandidate(11L + it, 10, 10) }
        assertFailsWith<IllegalArgumentException> {
            BlockUpdateBatch(
                targetSectionKey = 10L,
                neighborSectionKeys = neighbors.map { it.sectionKey },
                targetBlas = target,
                neighborBlases = neighbors,
                publicationToken = 1L
            )
        }
    }

    @Test
    fun f17_bva_batchMismatchKeysAndBlasesCountThrows() {
        val target = PreparedBlasCandidate(10L, 10, 10)
        val neighbors = listOf(PreparedBlasCandidate(11L, 10, 10))
        assertFailsWith<IllegalArgumentException> {
            BlockUpdateBatch(
                targetSectionKey = 10L,
                neighborSectionKeys = listOf(11L, 12L), // 2 keys
                targetBlas = target,
                neighborBlases = neighbors,             // 1 blas
                publicationToken = 1L
            )
        }
    }

    @Test
    fun f17_bva_batchPublicationPatchesAllUniqueSlots() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val target = PreparedBlasCandidate(100L, 10, 10, blasAddress = 0x111L)
        val n1 = PreparedBlasCandidate(101L, 10, 10, blasAddress = 0x222L)
        val n2 = PreparedBlasCandidate(102L, 10, 10, blasAddress = 0x333L)
        val batch = BlockUpdateBatch(100L, listOf(101L, 102L), target, listOf(n1, n2), 1L)

        val slots = InPlaceSlotPatcher.patchBatch(registry, batch, reclaimer, token)
        assertEquals(3, slots.size)
        assertEquals(3, slots.toSet().size, "Each section must be assigned a distinct slot")
    }

    // --- Feature 18 Boundaries (5 tests) ---

    @Test
    fun f18_bva_patchSlotAllocatesIfKeyNotPresent() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val slot = InPlaceSlotPatcher.patchSlot(registry, 500L, 0xABC000L, reclaimer, token)
        assertTrue(slot >= 0)
        assertEquals(0xABC000L, registry.getRecord(slot)?.blasAddress)
    }

    @Test
    fun f18_bva_patchSlotPreservesSlotIdAcrossMultipleEdits() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val initialSlot = registry.register(500L, 0x1000L, 0)
        val s1 = InPlaceSlotPatcher.patchSlot(registry, 500L, 0x2000L, reclaimer, token)
        val s2 = InPlaceSlotPatcher.patchSlot(registry, 500L, 0x3000L, reclaimer, token)

        assertEquals(initialSlot, s1)
        assertEquals(initialSlot, s2)
        assertEquals(0x3000L, registry.getRecord(initialSlot)?.blasAddress)
    }

    @Test
    fun f18_bva_patchSlotSameAddressDoesNotReclaim() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        registry.register(500L, 0x1000L, 0)
        // Patch with SAME address
        InPlaceSlotPatcher.patchSlot(registry, 500L, 0x1000L, reclaimer, token)
        assertEquals(0, reclaimer.pendingCount, "Patching with identical BLAS address should not retire buffer")
    }

    @Test
    fun f18_bva_rapidRepatchingOfSingleSlotRetiresEveryOldBlas() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        registry.register(500L, 0x1000L, 0)
        for (i in 1..10) {
            InPlaceSlotPatcher.patchSlot(registry, 500L, 0x1000L + i, reclaimer, token)
        }
        assertEquals(10, reclaimer.pendingCount, "All 10 replaced BLAS buffers must be retired")
    }

    @Test
    fun f18_bva_patchSlotLeavesNeighborSlotsUnchanged() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val s1 = registry.register(1L, 0x10L, 0)
        val s2 = registry.register(2L, 0x20L, 0)

        InPlaceSlotPatcher.patchSlot(registry, 1L, 0x99L, reclaimer, token)
        assertEquals(0x20L, registry.getRecord(s2)?.blasAddress)
        assertEquals(s2, registry.getSlot(2L))
    }
}

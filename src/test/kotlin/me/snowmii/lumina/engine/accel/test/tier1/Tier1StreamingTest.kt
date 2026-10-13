package me.snowmii.lumina.engine.accel.test.tier1

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier1StreamingTest {

    // --- Feature 14: Horizon Chunk Cost Accounting (5 tests) ---

    @Test
    fun f14_baseCostIs100WorkUnits() {
        val emptyChunk = PreparedBlasCandidate(sectionKey = 1L, triangleCount = 0, stagingBytes = 0)
        assertEquals(100, emptyChunk.computeWorkCost(), "Empty section must incur base cost of 100 units")
    }

    @Test
    fun f14_triangleCostIs1WorkUnitPerTriangle() {
        val chunk = PreparedBlasCandidate(sectionKey = 2L, triangleCount = 500, stagingBytes = 0)
        assertEquals(100 + 500, chunk.computeWorkCost())
    }

    @Test
    fun f14_stagingByteCostIsOnePercentOfBytes() {
        val chunk = PreparedBlasCandidate(sectionKey = 3L, triangleCount = 0, stagingBytes = 20_000)
        // 20000 * 0.01 = 200
        assertEquals(100 + 200, chunk.computeWorkCost())
    }

    @Test
    fun f14_combinedCostAccountsForTrianglesAndStaging() {
        val chunk = PreparedBlasCandidate(sectionKey = 4L, triangleCount = 1200, stagingBytes = 45_000)
        // 100 + 1200 + 450 = 1750
        assertEquals(1750, chunk.computeWorkCost())
    }

    @Test
    fun f14_complexChunkHasHigherCostThanSimpleChunk() {
        val ocean = PreparedBlasCandidate(sectionKey = 10L, triangleCount = 120, stagingBytes = 3_000)
        val jungleCave = PreparedBlasCandidate(sectionKey = 11L, triangleCount = 8_500, stagingBytes = 250_000)
        assertTrue(jungleCave.computeWorkCost() > ocean.computeWorkCost())
    }

    // --- Feature 15: Work/Debt Budgeted Scheduler (5 tests) ---

    @Test
    fun f15_admitsWithinDefault10000Budget() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        // 5 chunks each costing 1500 units = 7500 total <= 10000
        val candidates = List(5) {
            PreparedBlasCandidate(it.toLong(), triangleCount = 1400, stagingBytes = 0)
        }
        val admitted = scheduler.admit(candidates, frameTimeDeficitNanos = 0)
        assertEquals(5, admitted.size)
    }

    @Test
    fun f15_throttlesAdmissionWhenBudgetExceeded() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        // 10 chunks each costing 2000 units -> accumulated 10000 after 5 chunks
        val candidates = List(10) {
            PreparedBlasCandidate(it.toLong(), triangleCount = 1900, stagingBytes = 0)
        }
        val admitted = scheduler.admit(candidates, frameTimeDeficitNanos = 0)
        assertEquals(5, admitted.size)
    }

    @Test
    fun f15_deficitThrottlesAllowanceByHalf() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        // With deficit, allowance drops to 5,000 units
        // Chunks cost 2000 units each: only 2 can fit (4,000 units <= 5,000)
        val candidates = List(5) {
            PreparedBlasCandidate(it.toLong(), triangleCount = 1900, stagingBytes = 0)
        }
        val admitted = scheduler.admit(candidates, frameTimeDeficitNanos = 1_000_000L)
        assertEquals(2, admitted.size)
    }

    @Test
    fun f15_urgentCameraFacingChunksCappedAtThree() {
        val scheduler = WorkBudgetedStreamingScheduler(maxUrgentSectionsPerFrame = 3)
        // 10 small urgent chunks (cost 200 each)
        val candidates = List(10) {
            PreparedBlasCandidate(it.toLong(), triangleCount = 100, stagingBytes = 0, isCameraFacingUrgent = true)
        }
        val admitted = scheduler.admit(candidates, frameTimeDeficitNanos = 0)
        assertEquals(3, admitted.size, "Urgent chunks per frame must be capped at 3 to prevent flick hitches")
    }

    @Test
    fun f15_oversizedChunkAdmittedAsSingleIfFirst() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        // 1 huge chunk costing 15,000 units
        val hugeChunk = PreparedBlasCandidate(1L, triangleCount = 14_900, stagingBytes = 0)
        val candidates = listOf(hugeChunk)
        val admitted = scheduler.admit(candidates, frameTimeDeficitNanos = 0)
        assertEquals(1, admitted.size, "Single oversized chunk must be admitted if admitted list was empty")
    }

    // --- Feature 16: Perimeter Shell Scanning (5 tests) ---

    @Test
    fun f16_smallMovementDetectedWithinOneSectionStep() {
        assertTrue(PerimeterScanner.isSmallMovement(0, 0))
        assertTrue(PerimeterScanner.isSmallMovement(1, 0))
        assertTrue(PerimeterScanner.isSmallMovement(0, -1))
        assertTrue(PerimeterScanner.isSmallMovement(1, 1)) // Diagonal corner step
        assertTrue(PerimeterScanner.isSmallMovement(-1, 1))
    }

    @Test
    fun f16_largeMovementDetectedAboveOneSectionStep() {
        assertFalse(PerimeterScanner.isSmallMovement(2, 0))
        assertFalse(PerimeterScanner.isSmallMovement(0, -2))
        assertFalse(PerimeterScanner.isSmallMovement(5, 5))
    }

    @Test
    fun f16_perimeterShellSizeIs8TimesRadius() {
        val shell1 = PerimeterScanner.scanPerimeterShell(0, 0, radius = 1)
        assertEquals(8, shell1.size)

        val shell2 = PerimeterScanner.scanPerimeterShell(0, 0, radius = 2)
        assertEquals(16, shell2.size)

        val shell32 = PerimeterScanner.scanPerimeterShell(0, 0, radius = 32)
        assertEquals(8 * 32, shell32.size, "Shell size for R=32 must be exactly 8 * 32 = 256 sections")
    }

    @Test
    fun f16_perimeterShellIncludesAllFourCorners() {
        val camX = 10
        val camZ = 20
        val r = 5
        val shell = PerimeterScanner.scanPerimeterShell(camX, camZ, r)
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(camX - r, camZ - r)))
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(camX + r, camZ - r)))
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(camX - r, camZ + r)))
        assertTrue(shell.contains(PerimeterScanner.SectionCoord(camX + r, camZ + r)))
    }

    @Test
    fun f16_concentricRingsScanAccumulatesConsecutiveShells() {
        val rings = PerimeterScanner.scanConcentricRings(0, 0, ringStart = 1, ringCount = 2)
        // Ring 1 has 8, Ring 2 has 16 -> 24 total
        assertEquals(24, rings.size)
    }

    // --- Feature 17: Atomic Block Update Batching (5 tests) ---

    @Test
    fun f17_batchRequiresNoMoreThanThreeBoundaryNeighbors() {
        val target = PreparedBlasCandidate(100L, 50, 1000)
        val n1 = PreparedBlasCandidate(101L, 40, 800)
        val n2 = PreparedBlasCandidate(102L, 45, 900)
        val n3 = PreparedBlasCandidate(103L, 42, 850)

        val batch = BlockUpdateBatch(
            targetSectionKey = 100L,
            neighborSectionKeys = listOf(101L, 102L, 103L),
            targetBlas = target,
            neighborBlases = listOf(n1, n2, n3),
            publicationToken = 1L
        )
        assertEquals(4, batch.allSectionKeys.size)
        assertEquals(4, batch.allBlases.size)
    }

    @Test
    fun f17_batchThrowsIfMoreThanThreeNeighborsProvided() {
        val target = PreparedBlasCandidate(100L, 50, 1000)
        val n = List(4) { PreparedBlasCandidate(101L + it, 10, 100) }
        assertFailsWith<IllegalArgumentException> {
            BlockUpdateBatch(
                targetSectionKey = 100L,
                neighborSectionKeys = n.map { it.sectionKey },
                targetBlas = target,
                neighborBlases = n,
                publicationToken = 2L
            )
        }
    }

    @Test
    fun f17_batchSupportsZeroNeighborsForInternalBlockEdit() {
        val target = PreparedBlasCandidate(50L, 100, 2000)
        val batch = BlockUpdateBatch(
            targetSectionKey = 50L,
            neighborSectionKeys = emptyList(),
            targetBlas = target,
            neighborBlases = emptyList(),
            publicationToken = 3L
        )
        assertEquals(1, batch.allSectionKeys.size)
        assertEquals(50L, batch.allSectionKeys[0])
    }

    @Test
    fun f17_batchContainsMatchingCandidateCounts() {
        val target = PreparedBlasCandidate(1L, 10, 10)
        val n1 = PreparedBlasCandidate(2L, 10, 10)
        val batch = BlockUpdateBatch(
            targetSectionKey = 1L,
            neighborSectionKeys = listOf(2L),
            targetBlas = target,
            neighborBlases = listOf(n1),
            publicationToken = 4L
        )
        assertEquals(2, batch.allBlases.size)
    }

    @Test
    fun f17_atomicBatchCommittedInSinglePublicationToken() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(100L)

        val target = PreparedBlasCandidate(10L, 100, 1000, blasAddress = 0xAAAL)
        val n1 = PreparedBlasCandidate(11L, 80, 800, blasAddress = 0xBBBL)
        val batch = BlockUpdateBatch(10L, listOf(11L), target, listOf(n1), publicationToken = 100L)

        val slots = InPlaceSlotPatcher.patchBatch(registry, batch, reclaimer, token)
        assertEquals(2, slots.size)
        assertEquals(0xAAAL, registry.getRecord(slots[0])?.blasAddress)
        assertEquals(0xBBBL, registry.getRecord(slots[1])?.blasAddress)
    }

    // --- Feature 18: In-Place Block Slot Patching (5 tests) ---

    @Test
    fun f18_patchingExistingSlotPreservesLogicalSlotId() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val s0 = registry.register(42L, 0x1111L, 0)
        val patchedSlot = InPlaceSlotPatcher.patchSlot(registry, 42L, 0x2222L, reclaimer, token)

        assertEquals(s0, patchedSlot, "In-place patch must preserve persistent LogicalSlot ID")
        assertEquals(0x2222L, registry.getRecord(s0)?.blasAddress)
    }

    @Test
    fun f18_oldBlasEnqueuedForDeferredReclamationUponPatch() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L, isCompleted = false)

        val s0 = registry.register(42L, 0x1111L, 0)
        InPlaceSlotPatcher.patchSlot(registry, 42L, 0x2222L, reclaimer, token)

        assertEquals(1, reclaimer.pendingCount)
        token.isCompleted = true
        val ready = reclaimer.pollReclamations()
        assertEquals(1, ready.size)
        assertEquals(0x1111L, ready[0].blasAddress, "Old BLAS address must be retired to reclaimer")
    }

    @Test
    fun f18_inPlacePatchPreservesGeometryBaseRecord() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val s0 = registry.register(77L, 0x1000L, geometryBase = 4)
        InPlaceSlotPatcher.patchSlot(registry, 77L, 0x2000L, reclaimer, token)

        assertEquals(4, registry.getRecord(s0)?.geometryBase)
    }

    @Test
    fun f18_inPlacePatchDoesNotShiftOtherSlots() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val s0 = registry.register(1L, 0x100L, 0)
        val s1 = registry.register(2L, 0x200L, 0)
        val s2 = registry.register(3L, 0x300L, 0)

        // Patch slot s1
        InPlaceSlotPatcher.patchSlot(registry, 2L, 0x999L, reclaimer, token)

        assertEquals(s0, registry.getSlot(1L))
        assertEquals(s1, registry.getSlot(2L))
        assertEquals(s2, registry.getSlot(3L))
    }

    @Test
    fun f18_patchingUnregisteredSectionAllocatesNewSlot() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val slot = InPlaceSlotPatcher.patchSlot(registry, 999L, 0x555L, reclaimer, token)
        assertTrue(slot >= 0)
        assertEquals(0x555L, registry.getRecord(slot)?.blasAddress)
    }
}

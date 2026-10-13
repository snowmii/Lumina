package me.snowmii.lumina.engine.accel.test.tier1

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier1DynamicAndPerfTest {

    // --- Feature 19: Truly Rigid Entity Classification (5 tests) ---

    @Test
    fun f19_minecartAndBoatClassifiedAsTrulyRigid() {
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.MINECART))
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.BOAT))
    }

    @Test
    fun f19_projectilesAndItemsClassifiedAsTrulyRigid() {
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ARROW))
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.TRIDENT))
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.DROPPED_ITEM))
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.FALLING_BLOCK))
    }

    @Test
    fun f19_livingPlayerAndZombiesClassifiedAsDeformingSkeletal() {
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.PLAYER))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ZOMBIE))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.SKELETON))
    }

    @Test
    fun f19_animalsAndVillagersClassifiedAsDeformingSkeletal() {
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.COW))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.VILLAGER))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.CREEPER))
    }

    @Test
    fun f19_allEnumValuesCoveredConsistently() {
        for (type in TestEntityType.values()) {
            val isRigid = DynamicEntityClassifier.isTrulyRigid(type)
            val expectedRigid = when (type) {
                TestEntityType.MINECART,
                TestEntityType.BOAT,
                TestEntityType.ARROW,
                TestEntityType.TRIDENT,
                TestEntityType.DROPPED_ITEM,
                TestEntityType.FALLING_BLOCK -> true
                else -> false
            }
            assertEquals(expectedRigid, isRigid)
        }
    }

    // --- Feature 20: Rigid 48-byte Transform Patch (5 tests) ---

    @Test
    fun f20_patches12FloatsAtSlotOffset() {
        val patcher = RigidTransformPatcher()
        val instanceBuffer = FloatArray(64) // 4 instances
        val slot = 2
        val mat = floatArrayOf(
            1f, 0f, 0f, 10f,
            0f, 1f, 0f, 20f,
            0f, 0f, 1f, 30f
        )
        patcher.patchTransform(instanceBuffer, slot, mat)

        val base = slot * 16
        for (i in 0 until 12) {
            assertEquals(mat[i], instanceBuffer[base + i])
        }
        assertEquals(1, patcher.transformPatchCount)
    }

    @Test
    fun f20_leavesCustomIndexAndBlasAddressUntouched() {
        val patcher = RigidTransformPatcher()
        val instanceBuffer = FloatArray(16)
        // Set metadata at 12, 13, 14, 15
        instanceBuffer[12] = Float.fromBits(0x00FF0010)
        instanceBuffer[14] = Float.fromBits(0x1234)
        instanceBuffer[15] = Float.fromBits(0x5678)

        val mat = FloatArray(12) { (it + 1).toFloat() }
        patcher.patchTransform(instanceBuffer, 0, mat)

        assertEquals(Float.fromBits(0x00FF0010), instanceBuffer[12])
        assertEquals(Float.fromBits(0x1234), instanceBuffer[14])
        assertEquals(Float.fromBits(0x5678), instanceBuffer[15])
    }

    @Test
    fun f20_zeroBlasRebuildsForRigidEntities() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val mat = FloatArray(12)

        for (frame in 0 until 60) {
            patcher.patchTransform(buffer, 0, mat)
        }
        assertEquals(60, patcher.transformPatchCount)
        assertEquals(0, patcher.blasRebuildCount, "Rigid entity movement must incur 0 BLAS rebuilds")
    }

    @Test
    fun f20_throwsOnInvalidMatrixSize() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val badMat = FloatArray(16) // 4x4 instead of 3x4
        assertFailsWith<IllegalArgumentException> {
            patcher.patchTransform(buffer, 0, badMat)
        }
    }

    @Test
    fun f20_multipleSlotsPatchedIndependently() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(32)
        val mat0 = floatArrayOf(1f, 0f, 0f, 5f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f)
        val mat1 = floatArrayOf(1f, 0f, 0f, 25f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f)

        patcher.patchTransform(buffer, 0, mat0)
        patcher.patchTransform(buffer, 1, mat1)

        assertEquals(5f, buffer[3])
        assertEquals(25f, buffer[16 + 3])
    }

    // --- Feature 21: Deforming Skeletal Ring Pool (5 tests) ---

    @Test
    fun f21_allocatesScratchUnder32MbCeiling() {
        val pool = DeformingSkeletalRingPool()
        val allocated = pool.allocateScratch(1024 * 1024) // 1 MB
        assertTrue(allocated)
        assertEquals(1024 * 1024L, pool.allocatedBytes)
        assertEquals(0, pool.allocationSpikeCullCount)
    }

    @Test
    fun f21_resetsFrameClearsAllocatedBytes() {
        val pool = DeformingSkeletalRingPool()
        pool.allocateScratch(5 * 1024 * 1024)
        assertEquals(5 * 1024 * 1024L, pool.allocatedBytes)

        pool.resetFrame()
        assertEquals(0L, pool.allocatedBytes)
    }

    @Test
    fun f21_exceeding32MbCeilingRejectsAndCulls() {
        val pool = DeformingSkeletalRingPool()
        // Try allocating 33 MB
        val success = pool.allocateScratch(33L * 1024L * 1024L)
        assertFalse(success, "Allocation exceeding 32 MB must be rejected")
        assertEquals(1, pool.allocationSpikeCullCount)
        assertEquals(0L, pool.allocatedBytes)
    }

    @Test
    fun f21_consecutiveAllocationsAccumulateUpToCeiling() {
        val pool = DeformingSkeletalRingPool()
        // 32 chunks of 1 MB
        for (i in 0 until 32) {
            assertTrue(pool.allocateScratch(1024 * 1024))
        }
        assertEquals(32L * 1024L * 1024L, pool.allocatedBytes)

        // 33rd MB should fail
        assertFalse(pool.allocateScratch(1024 * 1024))
        assertEquals(1, pool.allocationSpikeCullCount)
    }

    @Test
    fun f21_customPoolCapacitySupported() {
        val pool = DeformingSkeletalRingPool(maxTransientBytes = 8L * 1024L * 1024L)
        assertTrue(pool.allocateScratch(7L * 1024L * 1024L))
        assertFalse(pool.allocateScratch(2L * 1024L * 1024L))
    }

    // --- Feature 22: Reachability Feature Flag Toggle (5 tests) ---

    @Test
    fun f22_defaultFlagIsDisabled() {
        ReachabilityFeatureFlag.setFlag(null)
        assertFalse(ReachabilityFeatureFlag.isEnabled())
    }

    @Test
    fun f22_flagEnabledViaSystemProperty() {
        ReachabilityFeatureFlag.setFlag(true)
        assertTrue(ReachabilityFeatureFlag.isEnabled())
        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun f22_flagDisabledReturnsNullBypassMode() {
        ReachabilityFeatureFlag.setFlag(false)
        val allSections = setOf(1L, 2L, 3L, 4L)
        val floodFill = setOf(1L, 2L)

        val result = ReachabilityFeatureFlag.filterReachableSections(allSections, floodFill)
        assertNull(result, "When flag is false, bypass mode must return null for full residency")
        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun f22_flagEnabledReturnsFloodFillSections() {
        ReachabilityFeatureFlag.setFlag(true)
        val allSections = setOf(1L, 2L, 3L, 4L)
        val floodFill = setOf(1L, 2L)

        val result = ReachabilityFeatureFlag.filterReachableSections(allSections, floodFill)
        assertEquals(floodFill, result)
        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun f22_flagHandlesCaseInsensitiveValues() {
        System.setProperty(ReachabilityFeatureFlag.PROPERTY_NAME, "TRUE")
        assertTrue(ReachabilityFeatureFlag.isEnabled())
        System.setProperty(ReachabilityFeatureFlag.PROPERTY_NAME, "False")
        assertFalse(ReachabilityFeatureFlag.isEnabled())
        ReachabilityFeatureFlag.setFlag(null)
    }

    // --- Feature 23: Hot-Path Zero Heap Allocation (5 tests) ---

    @Test
    fun f23_slotLookupAllocatesZeroHeapBytes() {
        val registry = LogicalSceneRegistry()
        for (i in 0 until 100) {
            registry.register(i.toLong(), 0x1000L + i, 0)
        }

        var dummy = 0
        val bytes = HotPathZeroAllocationAuditor.measureAllocations {
            for (i in 0 until 100) {
                dummy += registry.getSlot(i.toLong())
            }
        }
        assertEquals(0L, bytes, "Steady-state slot lookups must incur 0 heap allocations")
        assertTrue(dummy >= 0)
    }

    @Test
    fun f23_bitsetLookupAllocatesZeroHeapBytes() {
        val allocator = BitSetLogicalSlotAllocator(1024)
        for (i in 0 until 500) {
            allocator.allocate()
        }

        val bytes = HotPathZeroAllocationAuditor.measureAllocations {
            for (i in 0 until 500) {
                allocator.isAllocated(i)
            }
        }
        assertEquals(0L, bytes)
    }

    @Test
    fun f23_anchorCoordinateCalcAllocatesZeroHeapBytes() {
        val anchor = StationaryWorldAnchor(100L, 64L, 200L)
        var shouldReanchor = false
        val bytes = HotPathZeroAllocationAuditor.measureAllocations {
            for (i in 0 until 100) {
                shouldReanchor = anchor.shouldReanchor(110.0 + i, 64.0, 200.0)
            }
        }
        assertEquals(0L, bytes)
        assertFalse(shouldReanchor)
    }

    @Test
    fun f23_pagedTableOffsetMathAllocatesZeroHeapBytes() {
        val table = PagedGeometryTable(2048)
        var lastOffset = 0
        val bytes = HotPathZeroAllocationAuditor.measureAllocations {
            for (slot in 0 until 1000) {
                lastOffset = table.getByteOffset(slot)
            }
        }
        assertEquals(0L, bytes)
        assertTrue(lastOffset > 0)
    }

    @Test
    fun f23_rigidTransformPatchingAllocatesZeroHeapBytes() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val matrix = floatArrayOf(
            1f, 0f, 0f, 5f,
            0f, 1f, 0f, 10f,
            0f, 0f, 1f, 15f
        )
        val bytes = HotPathZeroAllocationAuditor.measureAllocations {
            patcher.patchTransform(buffer, 0, matrix)
        }
        assertEquals(0L, bytes, "Rigid transform patch must perform zero heap allocations")
    }
}

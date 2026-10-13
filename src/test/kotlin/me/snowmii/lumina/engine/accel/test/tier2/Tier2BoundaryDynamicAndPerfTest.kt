package me.snowmii.lumina.engine.accel.test.tier2

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier2BoundaryDynamicAndPerfTest {

    // --- Feature 19 Boundaries (5 tests) ---

    @Test
    fun f19_bva_droppedItemAndFallingBlockRigidInvariance() {
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.DROPPED_ITEM))
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.FALLING_BLOCK))
    }

    @Test
    fun f19_bva_arrowAndTridentProjectilesRigidInvariance() {
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ARROW))
        assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.TRIDENT))
    }

    @Test
    fun f19_bva_livingHostileMobsDeformingInvariance() {
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ZOMBIE))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.SKELETON))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.CREEPER))
    }

    @Test
    fun f19_bva_livingPassiveMobsDeformingInvariance() {
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.COW))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.VILLAGER))
        assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.PLAYER))
    }

    @Test
    fun f19_bva_classificationIsDeterministicAndPure() {
        val types = TestEntityType.values()
        for (i in 0 until 100) {
            val t = types[i % types.size]
            val r1 = DynamicEntityClassifier.isTrulyRigid(t)
            val r2 = DynamicEntityClassifier.isTrulyRigid(t)
            assertEquals(r1, r2)
        }
    }

    // --- Feature 20 Boundaries (5 tests) ---

    @Test
    fun f20_bva_patchAtFirstAndLastSlotInInstanceBuffer() {
        val patcher = RigidTransformPatcher()
        val capacity = 64
        val buffer = FloatArray(capacity * 16)
        val mat = FloatArray(12) { 1.0f }

        patcher.patchTransform(buffer, 0, mat)
        patcher.patchTransform(buffer, capacity - 1, mat)

        assertEquals(1.0f, buffer[0])
        assertEquals(1.0f, buffer[(capacity - 1) * 16])
    }

    @Test
    fun f20_bva_patchWithNegativeTranslations() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val mat = floatArrayOf(
            1f, 0f, 0f, -100f,
            0f, 1f, 0f, -200f,
            0f, 0f, 1f, -300f
        )
        patcher.patchTransform(buffer, 0, mat)
        assertEquals(-100f, buffer[3])
        assertEquals(-200f, buffer[7])
        assertEquals(-300f, buffer[11])
    }

    @Test
    fun f20_bva_patchThrowsIfSlotExceedsBuffer() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16) // Only 1 slot (0)
        val mat = FloatArray(12)
        assertFailsWith<IllegalArgumentException> {
            patcher.patchTransform(buffer, 1, mat)
        }
    }

    @Test
    fun f20_bva_patchThrowsIfMatrixHasIncorrectLength() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        assertFailsWith<IllegalArgumentException> {
            patcher.patchTransform(buffer, 0, FloatArray(11))
        }
        assertFailsWith<IllegalArgumentException> {
            patcher.patchTransform(buffer, 0, FloatArray(13))
        }
    }

    @Test
    fun f20_bva_patchConsecutiveTimesPreservesBufferIntegrity() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val mat1 = FloatArray(12) { 10f }
        val mat2 = FloatArray(12) { 20f }

        patcher.patchTransform(buffer, 0, mat1)
        assertEquals(10f, buffer[0])
        patcher.patchTransform(buffer, 0, mat2)
        assertEquals(20f, buffer[0])
        assertEquals(2, patcher.transformPatchCount)
    }

    // --- Feature 21 Boundaries (5 tests) ---

    @Test
    fun f21_bva_exact32MbAllocationSucceeds() {
        val pool = DeformingSkeletalRingPool()
        val exactly32Mb = 32L * 1024L * 1024L
        assertTrue(pool.allocateScratch(exactly32Mb))
        assertEquals(exactly32Mb, pool.allocatedBytes)
        assertEquals(0, pool.allocationSpikeCullCount)
    }

    @Test
    fun f21_bva_allocation32MbPlusOneByteFailsAndCulls() {
        val pool = DeformingSkeletalRingPool()
        val oneByteOver = (32L * 1024L * 1024L) + 1L
        assertFalse(pool.allocateScratch(oneByteOver))
        assertEquals(1, pool.allocationSpikeCullCount)
        assertEquals(0L, pool.allocatedBytes)
    }

    @Test
    fun f21_bva_zeroBytesAllocationSucceeds() {
        val pool = DeformingSkeletalRingPool()
        assertTrue(pool.allocateScratch(0L))
        assertEquals(0L, pool.allocatedBytes)
    }

    @Test
    fun f21_bva_poolResetRecoversBudgetCompletely() {
        val pool = DeformingSkeletalRingPool()
        pool.allocateScratch(30L * 1024L * 1024L)
        assertEquals(30L * 1024L * 1024L, pool.allocatedBytes)

        pool.resetFrame()
        assertEquals(0L, pool.allocatedBytes)
        assertTrue(pool.allocateScratch(32L * 1024L * 1024L), "After reset, full 32MB budget must be usable")
    }

    @Test
    fun f21_bva_manySmallAllocationsExhaustBudgetGracefully() {
        val pool = DeformingSkeletalRingPool()
        val chunkSize = 64 * 1024L // 64 KB
        val totalChunks = (32 * 1024 * 1024) / chunkSize // 512 chunks
        for (i in 0 until totalChunks) {
            assertTrue(pool.allocateScratch(chunkSize))
        }
        assertEquals(32L * 1024L * 1024L, pool.allocatedBytes)
        assertFalse(pool.allocateScratch(chunkSize))
        assertEquals(1, pool.allocationSpikeCullCount)
    }

    // --- Feature 22 Boundaries (5 tests) ---

    @Test
    fun f22_bva_emptyPropertyStringTreatedAsDisabled() {
        System.setProperty(ReachabilityFeatureFlag.PROPERTY_NAME, "")
        assertFalse(ReachabilityFeatureFlag.isEnabled())
        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun f22_bva_invalidPropertyStringTreatedAsDisabled() {
        System.setProperty(ReachabilityFeatureFlag.PROPERTY_NAME, "banana")
        assertFalse(ReachabilityFeatureFlag.isEnabled())
        System.setProperty(ReachabilityFeatureFlag.PROPERTY_NAME, "1")
        assertFalse(ReachabilityFeatureFlag.isEnabled())
        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun f22_bva_whitespacePaddedTrueTreatedAsEnabled() {
        System.setProperty(ReachabilityFeatureFlag.PROPERTY_NAME, "  true  ")
        assertTrue(ReachabilityFeatureFlag.isEnabled())
        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun f22_bva_rapidFlagTogglingProducesCorrectResults() {
        for (i in 0 until 50) {
            val enabled = (i % 2 == 0)
            ReachabilityFeatureFlag.setFlag(enabled)
            assertEquals(enabled, ReachabilityFeatureFlag.isEnabled())
        }
        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun f22_bva_filterReachableSectionsUnderBothModes() {
        val sections = setOf(10L, 20L, 30L)
        val floodFill = setOf(10L)

        ReachabilityFeatureFlag.setFlag(false)
        assertNull(ReachabilityFeatureFlag.filterReachableSections(sections, floodFill))

        ReachabilityFeatureFlag.setFlag(true)
        assertEquals(floodFill, ReachabilityFeatureFlag.filterReachableSections(sections, floodFill))

        ReachabilityFeatureFlag.setFlag(null)
    }

    // --- Feature 23 Boundaries (5 tests) ---

    @Test
    fun f23_bva_sustainedTenThousandSlotLookupsZeroAlloc() {
        val registry = LogicalSceneRegistry()
        for (i in 0 until 50) {
            registry.register(i.toLong(), 0x1000L + i, 0)
        }

        val bytes = HotPathZeroAllocationAuditor.measureAllocations(
            warmupIterations = 200,
            measuredIterations = 10_000
        ) {
            for (i in 0 until 50) {
                registry.getSlot(i.toLong())
            }
        }
        assertEquals(0L, bytes, "10,000 slot lookups must incur 0 heap allocations")
    }

    @Test
    fun f23_bva_sustainedBitsetScanZeroAlloc() {
        val allocator = BitSetLogicalSlotAllocator(256)
        for (i in 0 until 128) {
            allocator.allocate()
        }

        val bytes = HotPathZeroAllocationAuditor.measureAllocations(
            warmupIterations = 200,
            measuredIterations = 5_000
        ) {
            for (i in 0 until 128) {
                allocator.isAllocated(i)
            }
        }
        assertEquals(0L, bytes)
    }

    @Test
    fun f23_bva_sustainedAnchorDistanceEvaluationZeroAlloc() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L)
        val bytes = HotPathZeroAllocationAuditor.measureAllocations(
            warmupIterations = 200,
            measuredIterations = 5_000
        ) {
            anchor.shouldReanchor(100.0, 50.0, 200.0)
            anchor.shouldReanchor(2047.9, 0.0, 0.0)
        }
        assertEquals(0L, bytes)
    }

    @Test
    fun f23_bva_sustainedPagedTableOffsetZeroAlloc() {
        val table = PagedGeometryTable(1024)
        val bytes = HotPathZeroAllocationAuditor.measureAllocations(
            warmupIterations = 200,
            measuredIterations = 5_000
        ) {
            for (i in 0 until 64) {
                table.getByteOffset(i)
            }
        }
        assertEquals(0L, bytes)
    }

    @Test
    fun f23_bva_sustainedTransformPatchZeroAlloc() {
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val mat = FloatArray(12) { 1.5f }

        val bytes = HotPathZeroAllocationAuditor.measureAllocations(
            warmupIterations = 200,
            measuredIterations = 5_000
        ) {
            patcher.patchTransform(buffer, 0, mat)
        }
        assertEquals(0L, bytes)
    }
}

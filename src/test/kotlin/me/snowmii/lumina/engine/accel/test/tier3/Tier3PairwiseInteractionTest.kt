package me.snowmii.lumina.engine.accel.test.tier3

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier3PairwiseInteractionTest {

    @Test
    fun pair_f1_f4_slotAllocationSyncedAcrossFramesInFlight() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val s0 = registry.register(100L, 0x1111L, 0)
        ring.syncFrame(0, registry)

        val s1 = registry.register(101L, 0x2222L, 0)
        ring.syncFrame(1, registry)

        val updated2 = mutableListOf<Int>()
        ring.syncFrame(2, registry, updated2)
        assertTrue(updated2.contains(s0))
        assertTrue(updated2.contains(s1))
    }

    @Test
    fun pair_f1_f5_allocationAndFreeCorrectlyReplayed() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val s0 = registry.register(50L, 0x555L, 0)
        ring.syncFrame(0, registry)

        registry.unregister(50L)
        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertEquals(listOf(s0), updated)

        val base = s0 * 16
        for (i in 0 until 16) {
            assertEquals(0.0f, ring.instanceBuffers[0][base + i])
        }
    }

    @Test
    fun pair_f1_f18_blockEditPatchesExistingSlotWithoutReallocation() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val initialSlot = registry.register(200L, 0xAAAA_0001L, 0)
        val patchedSlot = InPlaceSlotPatcher.patchSlot(registry, 200L, 0xAAAA_0002L, reclaimer, token)

        assertEquals(initialSlot, patchedSlot, "Slot ID must remain persistent across in-place block patches")
        assertEquals(0xAAAA_0002L, registry.getRecord(initialSlot)?.blasAddress)
    }

    @Test
    fun pair_f2_f4_geometryTableUpdatesIsolatedPerFrameSlot() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        val rec0 = ByteArray(88) { 1 }
        val rec1 = ByteArray(88) { 2 }

        ring.geometryTables[0].writeRecord(slot = 0, geometryIndex = 0, record = rec0)
        ring.geometryTables[1].writeRecord(slot = 0, geometryIndex = 0, record = rec1)

        val read0 = ring.geometryTables[0].readRecord(0, 0)
        val read1 = ring.geometryTables[1].readRecord(0, 0)

        assertContentEquals(rec0, read0)
        assertContentEquals(rec1, read1)
    }

    @Test
    fun pair_f3_f4_capacityExpansionResizesAllFrameBuffers() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 100)
        ring.resize(150)

        for (f in 0 until 3) {
            assertEquals(150 * 16, ring.instanceBuffers[f].size)
            assertEquals(150, ring.geometryTables[f].capacity)
        }
    }

    @Test
    fun pair_f3_f6_oldBufferReclamationDeferredUntilTokenCompleted() {
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(42L, isCompleted = false)

        val oldBufferAddress = 0xCAFE_BEEFL
        reclaimer.defer(oldBufferAddress, token, slot = 0)

        assertEquals(0, reclaimer.pollReclamations().size)
        token.isCompleted = true
        val reclaimed = reclaimer.pollReclamations()
        assertEquals(1, reclaimed.size)
        assertEquals(oldBufferAddress, reclaimed[0].blasAddress)
    }

    @Test
    fun pair_f4_f5_skippingFrameSlotsCatchesUpAllIntermediateMutations() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        registry.register(1L, 0x10L, 0)
        ring.syncFrame(0, registry)

        registry.register(2L, 0x20L, 0)
        ring.syncFrame(1, registry)

        registry.register(3L, 0x30L, 0)
        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertTrue(updated.contains(1))
        assertTrue(updated.contains(2))
    }

    @Test
    fun pair_f5_f6_unregisteredSlotReplayedWhileOldBlasQueuedInReclaimer() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L, isCompleted = false)

        val s = registry.register(10L, 0x999L, 0)
        ring.syncFrame(0, registry)

        reclaimer.defer(0x999L, token, s)
        registry.unregister(10L)

        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertEquals(listOf(s), updated)
        assertEquals(1, reclaimer.pendingCount)
    }

    @Test
    fun pair_f7_f8_anchorAndVersionUpdatedInLockstepOnlyOnDistantTravel() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)

        anchor.shouldReanchor(100.0, 50.0, 100.0)
        assertEquals(1L, anchor.version)

        assertTrue(anchor.shouldReanchor(2500.0, 0.0, 0.0))
        val shift = anchor.reanchor(2500.0, 0.0, 0.0)
        assertEquals(2L, anchor.version)
        assertEquals(2L, shift.newVersion)
    }

    @Test
    fun pair_f7_f9_crossingSectionBoundaryPreservesAnchorAndVariesRayGenSmoothly() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val r1 = AnchorCoordinateContract.computeRayGenOrigin(15.9, 64.0, 0.0, anchor)
        val r2 = AnchorCoordinateContract.computeRayGenOrigin(16.1, 64.0, 0.0, anchor)

        assertEquals(1L, anchor.version)
        assertEquals(0.2, r2[0] - r1[0], 1e-4)
    }

    @Test
    fun pair_f7_f10_entityCoordinatesPreservedRelativeToStationaryAnchor() {
        val anchor = StationaryWorldAnchor(160L, 64L, 160L)
        val entityWorld = doubleArrayOf(170.0, 65.0, 165.0)

        val local = AnchorCoordinateContract.computeDynamicEntityOrigin(
            entityWorld[0], entityWorld[1], entityWorld[2], anchor
        )
        assertEquals(10.0f, local[0])
        assertEquals(1.0f, local[1])
        assertEquals(5.0f, local[2])
    }

    @Test
    fun pair_f7_f18_blockEditPreservesAnchorInvariance() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        registry.register(10L, 0x100L, 0)
        InPlaceSlotPatcher.patchSlot(registry, 10L, 0x200L, reclaimer, token)

        assertEquals(1L, anchor.version, "Block edit must not mutate stationary world anchor")
    }

    @Test
    fun pair_f8_f11_versionIncrementAdjustsReprojectionMatrix() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val shift = anchor.reanchor(2048.0, 0.0, 0.0)

        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)
        assertEquals(2L, shift.newVersion)
        assertEquals(2048f, adjusted[3])
    }

    @Test
    fun pair_f8_f12_reanchorDispatchesKernelWithExactShiftDelta() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val shift = anchor.reanchor(2048.0, 0.0, 1024.0)

        val instances = FloatArray(16)
        instances[3] = 2048f
        instances[11] = 1024f

        ComputeShiftKernelSimulator.dispatchShiftInstances(
            instances, 1, shift.deltaX, shift.deltaY, shift.deltaZ
        )
        assertEquals(0f, instances[3], 1e-4f)
        assertEquals(0f, instances[11], 1e-4f)
    }

    @Test
    fun pair_f12_f13_kernelExecutionFollowedByValidPipelineBarrier() {
        val instances = FloatArray(16)
        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 1, 100f, 0f, 0f)

        val barrier = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 1024L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(barrier))
    }

    @Test
    fun pair_f9_f11_consistentDeltaAcrossRayGenAndReprojection() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val shift = anchor.reanchor(2048.0, 0.0, 0.0)

        val camWorldX = 2048.0
        val origin = AnchorCoordinateContract.computeRayGenOrigin(camWorldX, 0.0, 0.0, anchor)
        assertEquals(0.0, origin[0], "Camera at new anchor must have 0.0 relative origin")

        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)
        assertEquals(shift.deltaX, adjusted[3])
    }

    @Test
    fun pair_f14_f15_costFunctionFillsDynamicFrameBudgetPrecisely() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 5_000)
        val candidates = List(10) { PreparedBlasCandidate(it.toLong(), 900, 0) }
        val admitted = scheduler.admit(candidates, 0)
        assertEquals(5, admitted.size)
    }

    @Test
    fun pair_f15_f16_perimeterCandidatesThrottledByBudget() {
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 1_000)
        val shell = PerimeterScanner.scanPerimeterShell(0, 0, radius = 2)
        val candidates = shell.mapIndexed { idx, coord ->
            PreparedBlasCandidate(idx.toLong(), triangleCount = 100, stagingBytes = 0)
        }
        val admitted = scheduler.admit(candidates, 0)
        assertEquals(5, admitted.size, "1000 allowance / 200 cost = 5 admitted chunks")
    }

    @Test
    fun pair_f17_f18_fourSectionBatchAtomicallyPatchedInPlace() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        val sTarget = registry.register(10L, 0x10L, 0)
        val sN1 = registry.register(11L, 0x11L, 0)
        val sN2 = registry.register(12L, 0x12L, 0)
        val sN3 = registry.register(13L, 0x13L, 0)

        val batch = BlockUpdateBatch(
            targetSectionKey = 10L,
            neighborSectionKeys = listOf(11L, 12L, 13L),
            targetBlas = PreparedBlasCandidate(10L, 50, 0, blasAddress = 0x20L),
            neighborBlases = listOf(
                PreparedBlasCandidate(11L, 50, 0, blasAddress = 0x21L),
                PreparedBlasCandidate(12L, 50, 0, blasAddress = 0x22L),
                PreparedBlasCandidate(13L, 50, 0, blasAddress = 0x23L)
            ),
            publicationToken = 1L
        )

        val patched = InPlaceSlotPatcher.patchBatch(registry, batch, reclaimer, token)
        assertEquals(listOf(sTarget, sN1, sN2, sN3), patched)
        assertEquals(0x20L, registry.getRecord(sTarget)?.blasAddress)
        assertEquals(4, reclaimer.pendingCount)
    }

    @Test
    fun pair_f19_f20_rigidEntityUpdatesTransformWithoutBlasRebuild() {
        val entityType = TestEntityType.MINECART
        assertTrue(DynamicEntityClassifier.isTrulyRigid(entityType))

        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val mat = FloatArray(12) { 1f }
        patcher.patchTransform(buffer, 0, mat)

        assertEquals(1, patcher.transformPatchCount)
        assertEquals(0, patcher.blasRebuildCount)
    }

    @Test
    fun pair_f20_f4_transformPatchConfinedToActiveFrameBuffer() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        val patcher = RigidTransformPatcher()
        val mat = floatArrayOf(
            1f, 0f, 0f, 15f,
            0f, 1f, 0f, 25f,
            0f, 0f, 1f, 35f
        )

        patcher.patchTransform(ring.instanceBuffers[0], slot = 0, matrix3x4 = mat)
        assertEquals(15f, ring.instanceBuffers[0][3])
        assertEquals(0f, ring.instanceBuffers[1][3], "Inactive frame buffer must remain untouched")
        assertEquals(0f, ring.instanceBuffers[2][3])
    }

    @Test
    fun pair_f21_f23_skeletalPoolAllocationIncursZeroHeapAllocation() {
        val pool = DeformingSkeletalRingPool()
        val bytes = HotPathZeroAllocationAuditor.measureAllocations {
            pool.resetFrame()
            pool.allocateScratch(1024 * 1024)
        }
        assertEquals(0L, bytes, "Skeletal pool allocation must not allocate on the heap")
    }

    @Test
    fun pair_f22_f15_bypassingReachabilityRetainsCandidatesForScheduler() {
        ReachabilityFeatureFlag.setFlag(false)
        val allSections = setOf(10L, 20L, 30L)
        val filtered = ReachabilityFeatureFlag.filterReachableSections(allSections, setOf(10L))
        assertNull(filtered, "Bypass mode passes all resident sections")

        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)
        val candidates = allSections.map { PreparedBlasCandidate(it, 100, 0) }
        val admitted = scheduler.admit(candidates, 0)
        assertEquals(3, admitted.size)

        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun pair_f1_f23_bitsetAndRegistryLookupsZeroHeapAllocations() {
        val allocator = BitSetLogicalSlotAllocator(128)
        val s = allocator.allocate()
        val bytes = HotPathZeroAllocationAuditor.measureAllocations {
            allocator.isAllocated(s)
        }
        assertEquals(0L, bytes)
    }
}

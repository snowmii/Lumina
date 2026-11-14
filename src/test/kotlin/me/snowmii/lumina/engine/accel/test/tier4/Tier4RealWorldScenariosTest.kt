package me.snowmii.lumina.engine.accel.test.tier4

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier4RealWorldScenariosTest {

    @Test
    fun scenario01_continuousSectionBoundaryCrossing() {
        val anchor = StationaryWorldAnchor(0L, 64L, 0L, version = 1L)
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 64)

        for (sec in 0 until 16) {
            registry.register(sec.toLong(), 0x1000L + sec, 0)
        }
        ring.syncFrame(0, registry)

        var posX = 0.0
        while (posX <= 64.0) {
            assertFalse(anchor.shouldReanchor(posX, 64.0, 0.0), "Anchor must remain invariant during walking")
            assertEquals(1L, anchor.version)

            val rayGenOrigin = AnchorCoordinateContract.computeRayGenOrigin(posX, 64.0, 0.0, anchor)
            assertEquals(posX, rayGenOrigin[0], 1e-4)

            posX += 2.5
        }

        val rayGenBuf = DoubleArray(3)
        val bytes = HotPathZeroAllocationAuditor.measureAllocations(warmupIterations = 50, measuredIterations = 1000) {
            anchor.shouldReanchor(32.5, 64.0, 0.0)
            AnchorCoordinateContract.computeRayGenOrigin(32.5, 64.0, 0.0, anchor, rayGenBuf)
        }
        assertEquals(0L, bytes, "Boundary traversal must incur zero heap allocation")
    }

    @Test
    fun scenario02_highSpeedTeleportationReanchor() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val instances = FloatArray(16 * 10)
        for (i in 0 until 10) {
            instances[i * 16 + 3] = 2500.0f
        }

        val targetX = 3000.0
        val targetY = 70.0
        val targetZ = 3000.0

        assertTrue(anchor.shouldReanchor(targetX, targetY, targetZ), "Must trigger re-anchor > 2048m")
        val shift = anchor.reanchor(targetX, targetY, targetZ)

        assertEquals(2L, anchor.version)
        assertEquals(3000L - (3000L % 16L), anchor.anchorX)
        assertEquals(2L, shift.newVersion)

        ComputeShiftKernelSimulator.dispatchShiftInstances(
            instances, 10, shift.deltaX, shift.deltaY, shift.deltaZ
        )
        val expectedTx = 2500.0f - shift.deltaX
        assertEquals(expectedTx, instances[3], 1e-4f)

        val barrier = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = instances.size * 4L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(barrier))

        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val adjustedMatrix = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)
        assertEquals(shift.deltaX, adjustedMatrix[3])

        val newRayOrigin = AnchorCoordinateContract.computeRayGenOrigin(targetX, targetY, targetZ, anchor)
        assertEquals(targetX - anchor.anchorX, newRayOrigin[0], 1e-4)
    }

    @Test
    fun scenario03_rapidMiningNeighborFaceUpdates() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 32)

        val s0 = registry.register(100L, 0x100L, 0)
        val s1 = registry.register(101L, 0x101L, 0)
        val s2 = registry.register(102L, 0x102L, 0)
        ring.syncFrame(0, registry)

        for (edit in 1..5) {
            val token = GpuCompletionToken(edit.toLong())
            val batch = BlockUpdateBatch(
                targetSectionKey = 100L,
                neighborSectionKeys = listOf(101L, 102L),
                targetBlas = PreparedBlasCandidate(100L, 100, 1000, blasAddress = 0x200L + edit),
                neighborBlases = listOf(
                    PreparedBlasCandidate(101L, 80, 800, blasAddress = 0x300L + edit),
                    PreparedBlasCandidate(102L, 90, 900, blasAddress = 0x400L + edit)
                ),
                publicationToken = edit.toLong()
            )
            val patchedSlots = InPlaceSlotPatcher.patchBatch(registry, batch, reclaimer, token)
            assertEquals(listOf(s0, s1, s2), patchedSlots, "Slot IDs must remain persistent across edits")
        }

        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertTrue(updated.contains(s0))
        assertTrue(updated.contains(s1))
        assertTrue(updated.contains(s2))
    }

    @Test
    fun scenario04_horizonChunkLoading64Radius() {
        val allocator = BitSetLogicalSlotAllocator(initialCapacity = 8192)
        val registry = LogicalSceneRegistry(allocator)
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)

        val perimeter = PerimeterScanner.scanPerimeterShell(0, 0, radius = 64)
        assertEquals(512, perimeter.size)

        val candidates = perimeter.mapIndexed { idx, coord ->
            PreparedBlasCandidate(
                sectionKey = (coord.x.toLong() shl 32) or (coord.z.toLong() and 0xFFFFFFFFL),
                triangleCount = 400,
                stagingBytes = 10_000
            )
        }

        var admittedTotal = 0
        var remaining = candidates
        while (remaining.isNotEmpty()) {
            val batch = scheduler.admit(remaining, frameTimeDeficitNanos = 0)
            assertTrue(batch.isNotEmpty())
            for (item in batch) {
                registry.register(item.sectionKey, item.blasAddress, 0)
                admittedTotal++
            }
            remaining = remaining.subList(batch.size, remaining.size)
        }

        assertEquals(512, admittedTotal)
        assertEquals(512, allocator.activeCount)
    }

    @Test
    fun scenario05_heavyEntitySimulation() {
        val patcher = RigidTransformPatcher()
        val pool = DeformingSkeletalRingPool(maxTransientBytes = 32L * 1024L * 1024L)
        val instanceBuffer = FloatArray(16 * 200)

        for (i in 0 until 50) {
            assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.MINECART))
            val mat = floatArrayOf(
                1f, 0f, 0f, i.toFloat(),
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f
            )
            patcher.patchTransform(instanceBuffer, slot = i, matrix3x4 = mat)
        }
        assertEquals(50, patcher.transformPatchCount)
        assertEquals(0, patcher.blasRebuildCount)

        for (i in 0 until 100) {
            assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ZOMBIE))
            assertTrue(pool.allocateScratch(128 * 1024L))
        }
        assertEquals(100 * 128 * 1024L, pool.allocatedBytes)
        assertEquals(0, pool.allocationSpikeCullCount)
    }

    @Test
    fun scenario06_caveExplorationReachabilityToggle() {
        val allSections = (1L..50L).toSet()
        val visibleCaveSections = (1L..15L).toSet()

        ReachabilityFeatureFlag.setFlag(false)
        val bypassResult = ReachabilityFeatureFlag.filterReachableSections(allSections, visibleCaveSections)
        assertNull(bypassResult, "Bypass mode must return null for full TLAS inclusion")

        ReachabilityFeatureFlag.setFlag(true)
        val activeResult = ReachabilityFeatureFlag.filterReachableSections(allSections, visibleCaveSections)
        assertEquals(visibleCaveSections, activeResult)

        ReachabilityFeatureFlag.setFlag(null)
    }

    @Test
    fun scenario07_steadyStateCameraRotation() {
        val anchor = StationaryWorldAnchor(0L, 64L, 0L, version = 1L)

        for (angle in 0 until 360 step 15) {
            assertFalse(anchor.shouldReanchor(0.0, 64.0, 0.0))
            assertEquals(1L, anchor.version)
        }

        val matrix = floatArrayOf(
            0.5f, 0f, 0f, 5f,
            0f, 0.5f, 0f, 10f,
            0f, 0f, 1f, 15f,
            0f, 0f, 0f, 1f
        )
        val noShift = AnchorShift(0f, 0f, 0f, 1L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(matrix, noShift)
        assertContentEquals(matrix, adjusted, "Zero-shift reprojection must not perturb camera matrix")
    }

    @Test
    fun scenario08_capacityThrashingAndEviction() {
        val allocator = BitSetLogicalSlotAllocator(initialCapacity = 100)
        val registry = LogicalSceneRegistry(allocator)
        val reclaimer = DeferredBlasReclaimer()

        for (i in 0 until 90) {
            registry.register(i.toLong(), 0x1000L + i, 0)
        }
        assertTrue(allocator.capacity >= 150)

        val token = GpuCompletionToken(1L)
        for (i in 0 until 30) {
            val key = i.toLong()
            val slot = registry.getSlot(key)
            reclaimer.defer(0x1000L + i, token, slot)
            registry.unregister(key)
        }

        assertEquals(60, allocator.activeCount)
        assertEquals(30, reclaimer.pendingCount)

        token.isCompleted = true
        val ready = reclaimer.pollReclamations()
        assertEquals(30, ready.size)
        assertEquals(0, reclaimer.pendingCount)
    }

    @Test
    fun scenario09_multiFrameConcurrencyStress() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 64)
        val reclaimer = DeferredBlasReclaimer()

        val s0 = registry.register(1L, 0x10L, 0)
        ring.syncFrame(0, registry)

        val t1 = GpuCompletionToken(1L)
        InPlaceSlotPatcher.patchSlot(registry, 1L, 0x20L, reclaimer, t1)
        ring.syncFrame(1, registry)

        val lowAddr0 = ring.instanceBuffers[0][s0 * 16 + 14].toRawBits().toLong() and 0xFFFFFFFFL
        assertEquals(0x10L, lowAddr0, "Frame 0 executing on GPU must not observe Frame 1's edit")

        val s1 = registry.register(2L, 0x30L, 0)
        ring.syncFrame(2, registry)

        val updated0 = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated0)
        assertTrue(updated0.contains(s0))
        assertTrue(updated0.contains(s1))
    }

    @Test
    fun scenario10_blockDestructionWhileMoving() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        registry.register(50L, 0x100L, 0)

        val movingPos = 17.0
        assertFalse(anchor.shouldReanchor(movingPos, 0.0, 0.0))

        val batch = BlockUpdateBatch(
            targetSectionKey = 50L,
            neighborSectionKeys = emptyList(),
            targetBlas = PreparedBlasCandidate(50L, 200, 1000, blasAddress = 0x200L),
            neighborBlases = emptyList(),
            publicationToken = 1L
        )
        val slots = InPlaceSlotPatcher.patchBatch(registry, batch, reclaimer, token)
        assertEquals(1, slots.size)
        assertEquals(1L, anchor.version, "Anchor must remain constant during combined movement and block edit")
    }

    @Test
    fun scenario11_mixedRigidProjectilesAndMobSwarm() {
        val patcher = RigidTransformPatcher()
        val pool = DeformingSkeletalRingPool()
        val buffer = FloatArray(16 * 100)

        for (i in 0 until 20) {
            assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ARROW))
            val mat = floatArrayOf(1f, 0f, 0f, (i * 2).toFloat(), 0f, 1f, 0f, 10f, 0f, 0f, 1f, 0f)
            patcher.patchTransform(buffer, i, mat)
        }
        assertEquals(20, patcher.transformPatchCount)
        assertEquals(0, patcher.blasRebuildCount)

        for (i in 0 until 30) {
            assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.SKELETON))
            assertTrue(pool.allocateScratch(64 * 1024L))
        }
        assertEquals(30 * 64 * 1024L, pool.allocatedBytes)
    }

    @Test
    fun scenario12_sustained10000FrameAllocationAudit() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L)
        val registry = LogicalSceneRegistry()
        for (i in 0 until 64) {
            registry.register(i.toLong(), 0x1000L + i, 0)
        }
        val patcher = RigidTransformPatcher()
        val buffer = FloatArray(16)
        val mat = FloatArray(12) { 1f }

        val bytes = HotPathZeroAllocationAuditor.measureAllocations(
            warmupIterations = 500,
            measuredIterations = 10_000
        ) {
            anchor.shouldReanchor(10.0, 5.0, 10.0)
            registry.getSlot(5L)
            patcher.patchTransform(buffer, 0, mat)
        }

        assertEquals(0L, bytes, "Sustained 10,000 frames must produce exactly 0 heap bytes allocated")
    }
}

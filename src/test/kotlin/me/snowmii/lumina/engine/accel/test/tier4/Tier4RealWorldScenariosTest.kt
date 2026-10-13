package me.snowmii.lumina.engine.accel.test.tier4

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

/**
 * Tier 4: Real-world application scenarios from TEST_INFRA.md.
 * Exercises complex multi-subsystem workflows under realistic gameplay conditions.
 */
class Tier4RealWorldScenariosTest {

    // Scenario 1: Walking across continuous 16-block section boundaries (F1, F4, F7, F8, F9, F23)
    @Test
    fun scenario01_continuousSectionBoundaryCrossing() {
        val anchor = StationaryWorldAnchor(0L, 64L, 0L, version = 1L)
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 64)

        // Populate initial resident sections
        for (sec in 0 until 16) {
            registry.register(sec.toLong(), 0x1000L + sec, 0)
        }
        ring.syncFrame(0, registry)

        // Player walks from X = 0.0 to X = 64.0 (crosses sections 0, 1, 2, 3)
        var posX = 0.0
        while (posX <= 64.0) {
            assertFalse(anchor.shouldReanchor(posX, 64.0, 0.0), "Anchor must remain invariant during walking")
            assertEquals(1L, anchor.version)

            val rayGenOrigin = AnchorCoordinateContract.computeRayGenOrigin(posX, 64.0, 0.0, anchor)
            assertEquals(posX, rayGenOrigin[0], 1e-4)

            posX += 2.5 // Walking step
        }

        // Verify zero heap allocation during boundary checks
        val rayGenBuf = DoubleArray(3)
        val bytes = HotPathZeroAllocationAuditor.measureAllocations(warmupIterations = 50, measuredIterations = 1000) {
            anchor.shouldReanchor(32.5, 64.0, 0.0)
            AnchorCoordinateContract.computeRayGenOrigin(32.5, 64.0, 0.0, anchor, rayGenBuf)
        }
        assertEquals(0L, bytes, "Boundary traversal must incur zero heap allocation")
    }

    // Scenario 2: High-speed flight / teleportation > 2,048 m with re-anchor (F7, F8, F9, F10, F11, F12, F13)
    @Test
    fun scenario02_highSpeedTeleportationReanchor() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val instances = FloatArray(16 * 10) // 10 resident instances
        for (i in 0 until 10) {
            instances[i * 16 + 3] = 2500.0f
        }

        // Teleport to (3000, 70, 3000)
        val targetX = 3000.0
        val targetY = 70.0
        val targetZ = 3000.0

        assertTrue(anchor.shouldReanchor(targetX, targetY, targetZ), "Must trigger re-anchor > 2048m")
        val shift = anchor.reanchor(targetX, targetY, targetZ)

        assertEquals(2L, anchor.version)
        assertEquals(3000L - (3000L % 16L), anchor.anchorX)
        assertEquals(2L, shift.newVersion)

        // Compute kernel shifts instances
        ComputeShiftKernelSimulator.dispatchShiftInstances(
            instances, 10, shift.deltaX, shift.deltaY, shift.deltaZ
        )
        val expectedTx = 2500.0f - shift.deltaX
        assertEquals(expectedTx, instances[3], 1e-4f)

        // Pipeline barrier 2 validation
        val barrier = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = instances.size * 4L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(barrier))

        // TAA reprojection adjustment
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val adjustedMatrix = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)
        assertEquals(shift.deltaX, adjustedMatrix[3])

        // RayGen origin resynced
        val newRayOrigin = AnchorCoordinateContract.computeRayGenOrigin(targetX, targetY, targetZ, anchor)
        assertEquals(targetX - anchor.anchorX, newRayOrigin[0], 1e-4)
    }

    // Scenario 3: Rapid mining/placing blocks affecting adjacent section faces (F1, F5, F17, F18, F23)
    @Test
    fun scenario03_rapidMiningNeighborFaceUpdates() {
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 32)

        // Setup 4 adjacent sections
        val s0 = registry.register(100L, 0x100L, 0)
        val s1 = registry.register(101L, 0x101L, 0)
        val s2 = registry.register(102L, 0x102L, 0)
        ring.syncFrame(0, registry)

        // Rapidly break 5 blocks on boundary face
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

        // Active frame sync catches up all edits
        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertTrue(updated.contains(s0))
        assertTrue(updated.contains(s1))
        assertTrue(updated.contains(s2))
    }

    // Scenario 4: Horizon chunk loading under heavy render distance (64 chunks) (F1, F3, F14, F15, F16)
    @Test
    fun scenario04_horizonChunkLoading64Radius() {
        val allocator = BitSetLogicalSlotAllocator(initialCapacity = 8192)
        val registry = LogicalSceneRegistry(allocator)
        val scheduler = WorkBudgetedStreamingScheduler(maxWorkUnitsPerFrame = 10_000)

        // Outer shell at R=64 has 8 * 64 = 512 chunks
        val perimeter = PerimeterScanner.scanPerimeterShell(0, 0, radius = 64)
        assertEquals(512, perimeter.size)

        val candidates = perimeter.mapIndexed { idx, coord ->
            PreparedBlasCandidate(
                sectionKey = (coord.x.toLong() shl 32) or (coord.z.toLong() and 0xFFFFFFFFL),
                triangleCount = 400,
                stagingBytes = 10_000 // cost = 100 + 400 + 100 = 600 units
            )
        }

        // Admit across frames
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

    // Scenario 5: Heavy entity simulation (minecart train + mob swarm) (F19, F20, F21, F23)
    @Test
    fun scenario05_heavyEntitySimulation() {
        val patcher = RigidTransformPatcher()
        val pool = DeformingSkeletalRingPool(maxTransientBytes = 32L * 1024L * 1024L)
        val instanceBuffer = FloatArray(16 * 200)

        // 50 minecarts (rigid)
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

        // 100 zombies (deforming skeletal) -> 128 KB each = 12.8 MB total (< 32 MB)
        for (i in 0 until 100) {
            assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ZOMBIE))
            assertTrue(pool.allocateScratch(128 * 1024L))
        }
        assertEquals(100 * 128 * 1024L, pool.allocatedBytes)
        assertEquals(0, pool.allocationSpikeCullCount)
    }

    // Scenario 6: Cave exploration with -Dlumina.culling.reachability toggled (F22, F23)
    @Test
    fun scenario06_caveExplorationReachabilityToggle() {
        val allSections = (1L..50L).toSet()
        val visibleCaveSections = (1L..15L).toSet()

        // 1. Feature flag disabled (Bypass mode)
        ReachabilityFeatureFlag.setFlag(false)
        val bypassResult = ReachabilityFeatureFlag.filterReachableSections(allSections, visibleCaveSections)
        assertNull(bypassResult, "Bypass mode must return null for full TLAS inclusion")

        // 2. Feature flag enabled (Active flood fill mode)
        ReachabilityFeatureFlag.setFlag(true)
        val activeResult = ReachabilityFeatureFlag.filterReachableSections(allSections, visibleCaveSections)
        assertEquals(visibleCaveSections, activeResult)

        ReachabilityFeatureFlag.setFlag(null)
    }

    // Scenario 7: Steady-state camera rotation with TAA temporal reprojection (F7, F8, F11, F23)
    @Test
    fun scenario07_steadyStateCameraRotation() {
        val anchor = StationaryWorldAnchor(0L, 64L, 0L, version = 1L)

        // Rotating camera around stationary position
        for (angle in 0 until 360 step 15) {
            assertFalse(anchor.shouldReanchor(0.0, 64.0, 0.0))
            assertEquals(1L, anchor.version)
        }

        // Reprojection matrix with 0 shift remains identical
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

    // Scenario 8: Maximum capacity chunk thrashing and horizon eviction (F1, F3, F6, F14, F15)
    @Test
    fun scenario08_capacityThrashingAndEviction() {
        val allocator = BitSetLogicalSlotAllocator(initialCapacity = 100)
        val registry = LogicalSceneRegistry(allocator)
        val reclaimer = DeferredBlasReclaimer()

        // Allocate up to 90 slots -> triggers growth to 150
        for (i in 0 until 90) {
            registry.register(i.toLong(), 0x1000L + i, 0)
        }
        assertTrue(allocator.capacity >= 150)

        // Evict 30 oldest horizon chunks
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

    // Scenario 9: Multi-frame concurrency stress (3 frames in flight racing updates) (F1, F4, F5, F6, F18)
    @Test
    fun scenario09_multiFrameConcurrencyStress() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 64)
        val reclaimer = DeferredBlasReclaimer()

        // Frame 0 records initial state
        val s0 = registry.register(1L, 0x10L, 0)
        ring.syncFrame(0, registry)

        // Frame 1 arrives: edit block at slot s0
        val t1 = GpuCompletionToken(1L)
        InPlaceSlotPatcher.patchSlot(registry, 1L, 0x20L, reclaimer, t1)
        ring.syncFrame(1, registry)

        // Verify Frame 0 buffer is still untouched on GPU
        val lowAddr0 = ring.instanceBuffers[0][s0 * 16 + 14].toRawBits().toLong() and 0xFFFFFFFFL
        assertEquals(0x10L, lowAddr0, "Frame 0 executing on GPU must not observe Frame 1's edit")

        // Frame 2 arrives: add new section
        val s1 = registry.register(2L, 0x30L, 0)
        ring.syncFrame(2, registry)

        // Frame 0 now reactivates for next round: catches up to revision 3
        val updated0 = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated0)
        assertTrue(updated0.contains(s0))
        assertTrue(updated0.contains(s1))
    }

    // Scenario 10: Block destruction while moving across anchor boundaries (F7, F8, F17, F18, F11)
    @Test
    fun scenario10_blockDestructionWhileMoving() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, version = 1L)
        val registry = LogicalSceneRegistry()
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(1L)

        registry.register(50L, 0x100L, 0)

        // Player moves from X=15.0 to X=17.0
        val movingPos = 17.0
        assertFalse(anchor.shouldReanchor(movingPos, 0.0, 0.0))

        // Block destroyed in section 50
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

    // Scenario 11: Mixed rigid projectiles + living mob swarm in loaded sections (F1, F19, F20, F21)
    @Test
    fun scenario11_mixedRigidProjectilesAndMobSwarm() {
        val patcher = RigidTransformPatcher()
        val pool = DeformingSkeletalRingPool()
        val buffer = FloatArray(16 * 100)

        // 20 arrows in flight (rigid)
        for (i in 0 until 20) {
            assertTrue(DynamicEntityClassifier.isTrulyRigid(TestEntityType.ARROW))
            val mat = floatArrayOf(1f, 0f, 0f, (i * 2).toFloat(), 0f, 1f, 0f, 10f, 0f, 0f, 1f, 0f)
            patcher.patchTransform(buffer, i, mat)
        }
        assertEquals(20, patcher.transformPatchCount)
        assertEquals(0, patcher.blasRebuildCount)

        // 30 skeletons (skeletal deforming mobs)
        for (i in 0 until 30) {
            assertFalse(DynamicEntityClassifier.isTrulyRigid(TestEntityType.SKELETON))
            assertTrue(pool.allocateScratch(64 * 1024L))
        }
        assertEquals(30 * 64 * 1024L, pool.allocatedBytes)
    }

    // Scenario 12: Sustained 10,000-frame render loop allocation audit (F23)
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
            // Steady-state render maintenance operations
            anchor.shouldReanchor(10.0, 5.0, 10.0)
            registry.getSlot(5L)
            patcher.patchTransform(buffer, 0, mat)
        }

        assertEquals(0L, bytes, "Sustained 10,000 frames must produce exactly 0 heap bytes allocated")
    }
}

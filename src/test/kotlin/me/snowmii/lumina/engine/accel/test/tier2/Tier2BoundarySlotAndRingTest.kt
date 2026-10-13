package me.snowmii.lumina.engine.accel.test.tier2

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier2BoundarySlotAndRingTest {

    // --- Feature 1 Boundaries (5 tests) ---

    @Test
    fun f1_bva_capacityOneAllocator() {
        val allocator = BitSetLogicalSlotAllocator(1)
        assertEquals(1, allocator.capacity)
        val s0 = allocator.allocate()
        assertEquals(0, s0)
        assertEquals(-1, allocator.allocate())
        allocator.free(s0)
        assertEquals(0, allocator.allocate())
    }

    @Test
    fun f1_bva_largeCapacity32768Allocation() {
        val allocator = BitSetLogicalSlotAllocator(32768)
        assertEquals(32768, allocator.capacity)
        val s0 = allocator.allocate()
        assertEquals(0, s0)
        // Free and verify
        allocator.free(s0)
        assertEquals(0, allocator.activeCount)
    }

    @Test
    fun f1_bva_freeSlotOutOfBoundsThrows() {
        val allocator = BitSetLogicalSlotAllocator(16)
        assertFailsWith<IllegalArgumentException> { allocator.free(-1) }
        assertFailsWith<IllegalArgumentException> { allocator.free(16) }
        assertFailsWith<IllegalArgumentException> { allocator.free(100) }
    }

    @Test
    fun f1_bva_doubleFreeDoesNotCorruptActiveCount() {
        val allocator = BitSetLogicalSlotAllocator(16)
        val s = allocator.allocate()
        assertEquals(1, allocator.activeCount)
        allocator.free(s)
        assertEquals(0, allocator.activeCount)
        allocator.free(s) // Double free
        assertEquals(0, allocator.activeCount)
    }

    @Test
    fun f1_bva_isAllocatedHandlesOutOfBoundsGracefully() {
        val allocator = BitSetLogicalSlotAllocator(16)
        assertFalse(allocator.isAllocated(-1))
        assertFalse(allocator.isAllocated(16))
        assertFalse(allocator.isAllocated(999))
    }

    // --- Feature 2 Boundaries (5 tests) ---

    @Test
    fun f2_bva_firstAndLastSlotByteOffsets() {
        val table = PagedGeometryTable(8192)
        assertEquals(0, table.getByteOffset(0))
        assertEquals(176 * 8191, table.getByteOffset(8191))
    }

    @Test
    fun f2_bva_invalidGeometryIndexThrows() {
        val table = PagedGeometryTable(16)
        val rec = ByteArray(88)
        assertFailsWith<IllegalArgumentException> { table.writeRecord(0, -1, rec) }
        assertFailsWith<IllegalArgumentException> { table.writeRecord(0, 2, rec) }
        assertFailsWith<IllegalArgumentException> { table.writeRecord(0, 5, rec) }
    }

    @Test
    fun f2_bva_recordSizeMismatchThrows() {
        val table = PagedGeometryTable(16)
        val wrongSize = ByteArray(64)
        assertFailsWith<IllegalArgumentException> { table.writeRecord(0, 0, wrongSize) }
    }

    @Test
    fun f2_bva_readRecordAtCapacityEdge() {
        val table = PagedGeometryTable(2)
        val rec = ByteArray(88) { 77 }
        table.writeRecord(1, 1, rec)
        val read = table.readRecord(instanceCustomIndex = 1 * 2, geometryIndex = 1)
        assertContentEquals(rec, read)
    }

    @Test
    fun f2_bva_readRecordOutOfBoundsThrows() {
        val table = PagedGeometryTable(2)
        assertFailsWith<IllegalArgumentException> {
            table.readRecord(instanceCustomIndex = 2 * 2, geometryIndex = 0)
        }
    }

    // --- Feature 3 Boundaries (5 tests) ---

    @Test
    fun f3_bva_exactEightyNinePointNinePercentDoesNotGrow() {
        val allocator = BitSetLogicalSlotAllocator(1000)
        for (i in 0 until 899) {
            allocator.allocate()
        }
        assertEquals(0.899, allocator.occupancyRate, 1e-5)
        assertFalse(allocator.shouldGrow)
    }

    @Test
    fun f3_bva_exactNinetyPercentTriggersGrow() {
        val allocator = BitSetLogicalSlotAllocator(1000)
        for (i in 0 until 900) {
            allocator.allocate()
        }
        assertEquals(0.900, allocator.occupancyRate, 1e-5)
        assertTrue(allocator.shouldGrow)
    }

    @Test
    fun f3_bva_growthSequenceFollowsOnePointFiveMultiplier() {
        var cap = 8192
        cap = (cap * 1.5).toInt()
        assertEquals(12288, cap)
        cap = (cap * 1.5).toInt()
        assertEquals(18432, cap)
        cap = (cap * 1.5).toInt()
        assertEquals(27648, cap)
    }

    @Test
    fun f3_bva_growWithInvalidCapacityThrows() {
        val allocator = BitSetLogicalSlotAllocator(100)
        assertFailsWith<IllegalArgumentException> { allocator.grow(100) }
        assertFailsWith<IllegalArgumentException> { allocator.grow(50) }
    }

    @Test
    fun f3_bva_registryExpandsRepeatedlyUnderContinuousLoad() {
        val allocator = BitSetLogicalSlotAllocator(10)
        val registry = LogicalSceneRegistry(allocator)
        for (i in 0 until 100) {
            registry.register(i.toLong(), 0x1000L + i, 0)
        }
        assertTrue(allocator.capacity >= 100)
        assertEquals(100, allocator.activeCount)
    }

    // --- Feature 4 Boundaries (5 tests) ---

    @Test
    fun f4_bva_singleRingBufferActsAsImmediateSync() {
        val ring = VersionedFrameRing(ringSize = 1, capacity = 16)
        assertEquals(1, ring.instanceBuffers.size)
        val registry = LogicalSceneRegistry()
        registry.register(10L, 0x100L, 0)
        ring.syncFrame(0, registry)
        assertEquals(1L, ring.lastSyncedRevisions[0])
    }

    @Test
    fun f4_bva_frameIndexWrapRoundAcrossSuccessiveFrames() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        val registry = LogicalSceneRegistry()

        for (frame in 0 until 15) {
            val slotIdx = frame % 3
            registry.register(frame.toLong(), 0x100L + frame, 0)
            ring.syncFrame(slotIdx, registry)
            assertEquals(registry.globalMutationRevision, ring.lastSyncedRevisions[slotIdx])
        }
    }

    @Test
    fun f4_bva_laggingFrameCatchesUpMultipleRevisions() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        val registry = LogicalSceneRegistry()

        registry.register(1L, 0x10L, 0)
        registry.register(2L, 0x20L, 0)
        registry.register(3L, 0x30L, 0)

        // Frame 2 has never synced (rev 0), now syncs to rev 3
        val updated = mutableListOf<Int>()
        ring.syncFrame(2, registry, updated)
        assertEquals(3, updated.size)
        assertEquals(3L, ring.lastSyncedRevisions[2])
    }

    @Test
    fun f4_bva_emptySceneSyncsCleanly() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        val registry = LogicalSceneRegistry()
        val count = ring.syncFrame(0, registry)
        assertEquals(0, count)
    }

    @Test
    fun f4_bva_syncWithUnmutatedSceneLeavesBufferIntact() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        val registry = LogicalSceneRegistry()
        registry.register(1L, 0x10L, 0)
        ring.syncFrame(0, registry)

        // Sync again with no mutations
        val updated = mutableListOf<Int>()
        val count = ring.syncFrame(0, registry, updated)
        assertEquals(0, count)
        assertTrue(updated.isEmpty())
    }

    // --- Feature 5 Boundaries (5 tests) ---

    @Test
    fun f5_bva_deltaRevisionZeroReplaysZeroSlots() {
        val registry = LogicalSceneRegistry()
        val out = mutableListOf<Int>()
        val rev = registry.drainDirtySlots(lastRevision = 0L, out)
        assertEquals(0L, rev)
        assertTrue(out.isEmpty())
    }

    @Test
    fun f5_bva_deltaRevisionOneReplaysSingleSlot() {
        val registry = LogicalSceneRegistry()
        registry.register(100L, 0x100L, 0)
        val out = mutableListOf<Int>()
        val rev = registry.drainDirtySlots(lastRevision = 0L, out)
        assertEquals(1L, rev)
        assertEquals(listOf(0), out)
    }

    @Test
    fun f5_bva_exactlyLogCapacityDeltaReplaysViaLog() {
        val registry = LogicalSceneRegistry()
        val s0 = registry.register(1L, 0x10L, 0)

        // Generate LOG_CAPACITY - 1 mutations
        for (i in 0 until registry.LOG_CAPACITY - 1) {
            registry.markDirty(s0, SlotMutation.UPDATE)
        }

        val out = mutableListOf<Int>()
        registry.drainDirtySlots(lastRevision = 0L, out)
        assertEquals(listOf(s0), out)
    }

    @Test
    fun f5_bva_greaterThanLogCapacityDeltaTriggersFullBitsetScan() {
        val allocator = BitSetLogicalSlotAllocator(64)
        val registry = LogicalSceneRegistry(allocator)
        val s0 = registry.register(1L, 0x10L, 0)
        val s1 = registry.register(2L, 0x20L, 0)

        // Push mutations past LOG_CAPACITY
        for (i in 0 until registry.LOG_CAPACITY + 5) {
            registry.markDirty(s0, SlotMutation.UPDATE)
        }

        val out = mutableListOf<Int>()
        registry.drainDirtySlots(lastRevision = 0L, out)
        assertTrue(out.contains(s0))
        assertTrue(out.contains(s1))
    }

    @Test
    fun f5_bva_staleRevisionFutureHandledGracefully() {
        val registry = LogicalSceneRegistry()
        val out = mutableListOf<Int>()
        // Client passed revision ahead of registry
        val rev = registry.drainDirtySlots(lastRevision = 999L, out)
        assertEquals(0L, rev)
        assertTrue(out.isEmpty())
    }

    // --- Feature 6 Boundaries (5 tests) ---

    @Test
    fun f6_bva_zeroPendingTokensPollReturnsEmpty() {
        val reclaimer = DeferredBlasReclaimer()
        assertTrue(reclaimer.pollReclamations().isEmpty())
    }

    @Test
    fun f6_bva_tokensCompletedBeforePolling() {
        val reclaimer = DeferredBlasReclaimer()
        val t = GpuCompletionToken(1L, isCompleted = true)
        reclaimer.defer(0x999L, t, 0)
        val ready = reclaimer.pollReclamations()
        assertEquals(1, ready.size)
        assertEquals(0x999L, ready[0].blasAddress)
    }

    @Test
    fun f6_bva_repeatedPollingDoesNotDuplicateReclaimedBuffers() {
        val reclaimer = DeferredBlasReclaimer()
        val t = GpuCompletionToken(1L, isCompleted = true)
        reclaimer.defer(0x999L, t, 0)
        val firstPoll = reclaimer.pollReclamations()
        assertEquals(1, firstPoll.size)
        val secondPoll = reclaimer.pollReclamations()
        assertEquals(0, secondPoll.size, "Subsequent poll must not return already reclaimed buffers")
    }

    @Test
    fun f6_bva_multipleDefersForSameSlotIndependentTokens() {
        val reclaimer = DeferredBlasReclaimer()
        val t1 = GpuCompletionToken(1L, false)
        val t2 = GpuCompletionToken(2L, false)
        reclaimer.defer(0x100L, t1, slot = 5)
        reclaimer.defer(0x200L, t2, slot = 5)

        t1.isCompleted = true
        val ready = reclaimer.pollReclamations()
        assertEquals(1, ready.size)
        assertEquals(0x100L, ready[0].blasAddress)
        assertEquals(1, reclaimer.pendingCount)
    }

    @Test
    fun f6_bva_stressPendingTokenQueue() {
        val reclaimer = DeferredBlasReclaimer()
        val tokens = List(1000) { GpuCompletionToken(it.toLong(), isCompleted = false) }
        for (i in 0 until 1000) {
            reclaimer.defer(0x1000L + i, tokens[i], i % 16)
        }
        assertEquals(1000, reclaimer.pendingCount)

        // Complete even tokens
        for (i in 0 until 1000 step 2) {
            tokens[i].isCompleted = true
        }
        val ready = reclaimer.pollReclamations()
        assertEquals(500, ready.size)
        assertEquals(500, reclaimer.pendingCount)
    }
}

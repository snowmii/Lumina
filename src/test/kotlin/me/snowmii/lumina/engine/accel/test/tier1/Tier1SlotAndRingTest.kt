package me.snowmii.lumina.engine.accel.test.tier1

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier1SlotAndRingTest {

    // --- Feature 1: Persistent Logical Slot Allocator (5 tests) ---

    @Test
    fun f1_allocateReturnsContiguousZeroBasedSlots() {
        val allocator = BitSetLogicalSlotAllocator(64)
        val s0 = allocator.allocate()
        val s1 = allocator.allocate()
        val s2 = allocator.allocate()
        assertEquals(0, s0)
        assertEquals(1, s1)
        assertEquals(2, s2)
        assertEquals(3, allocator.activeCount)
    }

    @Test
    fun f1_freedSlotIsReallocatedFirst() {
        val allocator = BitSetLogicalSlotAllocator(64)
        val s0 = allocator.allocate()
        val s1 = allocator.allocate()
        allocator.free(s0)
        assertFalse(allocator.isAllocated(s0))
        assertTrue(allocator.isAllocated(s1))
        val reallocated = allocator.allocate()
        assertEquals(s0, reallocated, "Freed lower slot index must be reused first by trailing zeros scan")
    }

    @Test
    fun f1_isAllocatedAccuratelyReflectsBitsetState() {
        val allocator = BitSetLogicalSlotAllocator(128)
        val s = allocator.allocate()
        assertTrue(allocator.isAllocated(s))
        assertFalse(allocator.isAllocated(s + 1))
        allocator.free(s)
        assertFalse(allocator.isAllocated(s))
    }

    @Test
    fun f1_registryPreservesLogicalSlotAcrossMultipleLookups() {
        val registry = LogicalSceneRegistry()
        val key = 10042L
        val slot = registry.register(key, 0xABC000L, 0)
        assertEquals(slot, registry.getSlot(key))
        assertEquals(slot, registry.getSlot(key))
        assertEquals(key, registry.getRecord(slot)?.sectionKey)
    }

    @Test
    fun f1_fullCapacityReturnsMinusOne() {
        val allocator = BitSetLogicalSlotAllocator(4)
        assertEquals(0, allocator.allocate())
        assertEquals(1, allocator.allocate())
        assertEquals(2, allocator.allocate())
        assertEquals(3, allocator.allocate())
        assertEquals(-1, allocator.allocate(), "Must return -1 when all bitset slots are exhausted")
    }

    // --- Feature 2: Paged Geometry Table Indexing (5 tests) ---

    @Test
    fun f2_fixed176BytesPerSlotAddressing() {
        val table = PagedGeometryTable(16)
        assertEquals(0, table.getByteOffset(0))
        assertEquals(176, table.getByteOffset(1))
        assertEquals(352, table.getByteOffset(2))
        assertEquals(176 * 15, table.getByteOffset(15))
    }

    @Test
    fun f2_readWriteOpaqueRecordRoundtrip() {
        val table = PagedGeometryTable(8)
        val opaqueBytes = ByteArray(88) { (it + 1).toByte() }
        table.writeRecord(slot = 3, geometryIndex = 0, record = opaqueBytes)

        val readBack = table.readRecord(instanceCustomIndex = 3 * 2, geometryIndex = 0)
        assertContentEquals(opaqueBytes, readBack)
    }

    @Test
    fun f2_readWriteNonOpaqueRecordRoundtrip() {
        val table = PagedGeometryTable(8)
        val nonOpaqueBytes = ByteArray(88) { (it + 42).toByte() }
        table.writeRecord(slot = 5, geometryIndex = 1, record = nonOpaqueBytes)

        val readBack = table.readRecord(instanceCustomIndex = 5 * 2, geometryIndex = 1)
        assertContentEquals(nonOpaqueBytes, readBack)
    }

    @Test
    fun f2_directIndexingWithoutPointers() {
        val table = PagedGeometryTable(4)
        val r0 = ByteArray(88) { 1 }
        val r1 = ByteArray(88) { 2 }
        table.writeRecord(1, 0, r0)
        table.writeRecord(1, 1, r1)

        // Shader direct access: instanceCustomIndex + gl_GeometryIndex
        val customIndex = 1 * 2 // slot 1 * 2
        assertContentEquals(r0, table.readRecord(customIndex, 0))
        assertContentEquals(r1, table.readRecord(customIndex, 1))
    }

    @Test
    fun f2_geometryTableResizePreservesExistingRecords() {
        val table = PagedGeometryTable(4)
        val testData = ByteArray(88) { 99 }
        table.writeRecord(2, 0, testData)

        table.resize(8)
        assertEquals(8, table.capacity)
        assertContentEquals(testData, table.readRecord(2 * 2, 0))
    }

    // --- Feature 3: Dynamic Capacity Growth (1.5x) (5 tests) ---

    @Test
    fun f3_growthMultiplierIsOnePointFive() {
        val allocator = BitSetLogicalSlotAllocator(100)
        assertEquals(150, allocator.nextGrownCapacity())
        val defaultAlloc = BitSetLogicalSlotAllocator(8192)
        assertEquals(12288, defaultAlloc.nextGrownCapacity())
    }

    @Test
    fun f3_growthTriggeredAtNinetyPercentOccupancy() {
        val allocator = BitSetLogicalSlotAllocator(10)
        for (i in 0 until 8) {
            allocator.allocate()
        }
        assertEquals(0.8, allocator.occupancyRate, 1e-4)
        assertFalse(allocator.shouldGrow)

        allocator.allocate() // 9 active out of 10 = 90%
        assertEquals(0.9, allocator.occupancyRate, 1e-4)
        assertTrue(allocator.shouldGrow)
    }

    @Test
    fun f3_growExpandsCapacityAndRetainsExistingAllocations() {
        val allocator = BitSetLogicalSlotAllocator(64)
        for (i in 0 until 64) {
            allocator.allocate()
        }
        assertEquals(64, allocator.activeCount)
        allocator.grow(96)
        assertEquals(96, allocator.capacity)
        assertEquals(64, allocator.activeCount)

        for (i in 0 until 64) {
            assertTrue(allocator.isAllocated(i))
        }
        val nextSlot = allocator.allocate()
        assertEquals(64, nextSlot)
    }

    @Test
    fun f3_registryAutoExpandsWhenReachingNinetyPercent() {
        val allocator = BitSetLogicalSlotAllocator(10)
        val registry = LogicalSceneRegistry(allocator)
        for (i in 0 until 9) {
            registry.register(i.toLong(), 0x1000L + i, 0)
        }
        assertTrue(allocator.capacity > 10, "Registry should have expanded capacity at >=90% occupancy")
    }

    @Test
    fun f3_versionedFrameRingResizesAllFrameBuffers() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 100)
        ring.resize(150)
        assertEquals(150, ring.capacity)
        for (i in 0 until 3) {
            assertEquals(150 * 16, ring.instanceBuffers[i].size)
            assertEquals(150, ring.geometryTables[i].capacity)
        }
    }

    // --- Feature 4: Versioned FIF Storage Ring (5 tests) ---

    @Test
    fun f4_tripleBufferingMaintainsThreeDistinctFrameBuffers() {
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)
        assertEquals(3, ring.instanceBuffers.size)
        assertNotSame(ring.instanceBuffers[0], ring.instanceBuffers[1])
        assertNotSame(ring.instanceBuffers[1], ring.instanceBuffers[2])
    }

    @Test
    fun f4_frameActivationSyncsOnlyActiveFrameBuffer() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        registry.register(101L, 0x5500L, 0)
        val updated0 = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated0)

        assertEquals(listOf(0), updated0)
        assertEquals(0L, ring.lastSyncedRevisions[1], "Frame slot 1 revision must remain unsynced")
        assertEquals(0L, ring.lastSyncedRevisions[2], "Frame slot 2 revision must remain unsynced")
    }

    @Test
    fun f4_eachFrameSlotIndependentlyTracksLastSyncedRevision() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        registry.register(1L, 0x100L, 0)
        ring.syncFrame(0, registry)
        assertEquals(1L, ring.lastSyncedRevisions[0])

        registry.register(2L, 0x200L, 0)
        ring.syncFrame(1, registry)
        assertEquals(2L, ring.lastSyncedRevisions[1])

        assertEquals(1L, ring.lastSyncedRevisions[0], "Frame 0 should retain revision 1 until its next activation")
    }

    @Test
    fun f4_sequentialFrameActivationReplaysAccumulatedMutations() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val s0 = registry.register(1L, 0x100L, 0)
        val s1 = registry.register(2L, 0x200L, 0)

        val updatedSlotsFrame2 = mutableListOf<Int>()
        ring.syncFrame(2, registry, updatedSlotsFrame2)
        assertTrue(updatedSlotsFrame2.contains(s0))
        assertTrue(updatedSlotsFrame2.contains(s1))
        assertEquals(2L, ring.lastSyncedRevisions[2])
    }

    @Test
    fun f4_inactiveFramesNeverMutateConcurrently() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val slot = registry.register(55L, 0xABCEL, 0)
        ring.syncFrame(0, registry)

        // Modify in registry
        registry.register(55L, 0x9999L, 0)

        // Check frame 0 buffer before sync: must NOT have 0x9999
        val base0 = slot * 16
        val lowAddr0 = ring.instanceBuffers[0][base0 + 14].toRawBits().toLong() and 0xFFFFFFFFL
        assertEquals(0xABCEL, lowAddr0, "Frame 0 buffer must remain immutable until re-synced")
    }

    // --- Feature 5: Dirty-Slot Replay Engine (5 tests) ---

    @Test
    fun f5_dirtySlotReplaySyncsOnlyModifiedSlots() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val s0 = registry.register(10L, 0x10L, 0)
        val s1 = registry.register(20L, 0x20L, 0)
        ring.syncFrame(0, registry)

        // Mutate only slot s1
        registry.register(20L, 0x25L, 0)

        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertEquals(listOf(s1), updated, "Only modified slot should be replayed")
    }

    @Test
    fun f5_multipleMutationsToSameSlotDeduplicatedInReplay() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val s0 = registry.register(10L, 0x10L, 0)
        ring.syncFrame(0, registry)

        // Mutate s0 twice before next sync
        registry.register(10L, 0x20L, 0)
        registry.register(10L, 0x30L, 0)

        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertEquals(listOf(s0), updated)
    }

    @Test
    fun f5_unregisteredSlotZeroesOutInstanceRecord() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val s0 = registry.register(10L, 0x10L, 0)
        ring.syncFrame(0, registry)

        registry.unregister(10L)
        ring.syncFrame(0, registry)

        val base = s0 * 16
        for (i in 0 until 16) {
            assertEquals(0.0f, ring.instanceBuffers[0][base + i], "Unregistered slot must be cleared")
        }
    }

    @Test
    fun f5_noMutationsProducesZeroReplayCount() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        registry.register(10L, 0x10L, 0)
        ring.syncFrame(0, registry)

        val updated = mutableListOf<Int>()
        val count = ring.syncFrame(0, registry, updated)
        assertEquals(0, count)
        assertTrue(updated.isEmpty())
    }

    @Test
    fun f5_mutationLogWrapTriggersFullBitsetResync() {
        val registry = LogicalSceneRegistry()
        val ring = VersionedFrameRing(ringSize = 3, capacity = 16)

        val s0 = registry.register(10L, 0x10L, 0)
        val s1 = registry.register(20L, 0x20L, 0)

        // Force lastSyncedRevision far in the past (> LOG_CAPACITY delta)
        ring.lastSyncedRevisions[0] = 0L
        for (i in 0 until registry.LOG_CAPACITY + 10) {
            registry.markDirty(s0, SlotMutation.UPDATE)
        }

        val updated = mutableListOf<Int>()
        ring.syncFrame(0, registry, updated)
        assertTrue(updated.contains(s0))
        assertTrue(updated.contains(s1))
    }

    // --- Feature 6: Deferred Memory Reclamation (5 tests) ---

    @Test
    fun f6_deferredResourceNotReclaimedBeforeTokenCompletion() {
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(tokenId = 1L, isCompleted = false)
        reclaimer.defer(0xDEADBEEFL, token, slot = 4)

        val ready = reclaimer.pollReclamations()
        assertTrue(ready.isEmpty(), "Resource must NOT be reclaimed while token is incomplete")
        assertEquals(1, reclaimer.pendingCount)
    }

    @Test
    fun f6_deferredResourceReclaimedImmediatelyUponTokenCompletion() {
        val reclaimer = DeferredBlasReclaimer()
        val token = GpuCompletionToken(tokenId = 1L, isCompleted = false)
        reclaimer.defer(0xDEADBEEFL, token, slot = 4)

        token.isCompleted = true
        val ready = reclaimer.pollReclamations()
        assertEquals(1, ready.size)
        assertEquals(0xDEADBEEFL, ready[0].blasAddress)
        assertEquals(4, ready[0].slot)
        assertEquals(0, reclaimer.pendingCount)
    }

    @Test
    fun f6_multipleTokensCompleteInArbitraryOrder() {
        val reclaimer = DeferredBlasReclaimer()
        val t1 = GpuCompletionToken(1L, false)
        val t2 = GpuCompletionToken(2L, false)
        reclaimer.defer(0x1111L, t1, 1)
        reclaimer.defer(0x2222L, t2, 2)

        t2.isCompleted = true
        val ready = reclaimer.pollReclamations()
        assertEquals(1, ready.size)
        assertEquals(0x2222L, ready[0].blasAddress)
        assertEquals(1, reclaimer.pendingCount)

        t1.isCompleted = true
        val ready2 = reclaimer.pollReclamations()
        assertEquals(1, ready2.size)
        assertEquals(0x1111L, ready2[0].blasAddress)
        assertEquals(0, reclaimer.pendingCount)
    }

    @Test
    fun f6_pollingEmptyReclaimerReturnsEmptyList() {
        val reclaimer = DeferredBlasReclaimer()
        assertEquals(0, reclaimer.pollReclamations().size)
    }

    @Test
    fun f6_reclaimQueueHandlesManyRetiredBuffersSafely() {
        val reclaimer = DeferredBlasReclaimer()
        val tokens = List(50) { GpuCompletionToken(it.toLong(), false) }
        for (i in 0 until 50) {
            reclaimer.defer(0x1000L + i, tokens[i], i)
        }
        assertEquals(50, reclaimer.pendingCount)

        for (i in 0 until 25) {
            tokens[i].isCompleted = true
        }
        val ready = reclaimer.pollReclamations()
        assertEquals(25, ready.size)
        assertEquals(25, reclaimer.pendingCount)
    }
}

package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.engine.accel.ring.CircularMutationLog
import me.snowmii.lumina.engine.accel.ring.DeferredBlasReclaimer
import me.snowmii.lumina.engine.accel.ring.VersionedFrameRing
import me.snowmii.lumina.engine.accel.slot.PersistentLogicalSceneRegistry
import me.snowmii.lumina.vk.GpuCompletionToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Regressions exercise the production registry and replay, rather than the milestone simulations. */
class LogicalSceneStorageTest {
    @Test
    fun rollbackPreservesHolesAndResidentSlotIndices() {
        val registry = PersistentLogicalSceneRegistry(8)
        assertEquals(0, registry.register(11L, 101L, 0))
        assertEquals(1, registry.register(22L, 202L, 2))
        assertEquals(2, registry.register(33L, 303L, 4))
        registry.unregister(22L)
        registry.beginTransaction()
        registry.unregister(11L)
        assertEquals(0, registry.register(44L, 404L, 0))
        assertEquals(1, registry.register(55L, 505L, 2))
        registry.register(33L, 999L, 6)
        registry.rollbackTransaction()
        assertEquals(0, registry.getSlot(11L))
        assertEquals(2, registry.getSlot(33L))
        assertEquals(-1, registry.getSlot(44L))
        assertEquals(-1, registry.getSlot(55L))
        assertFalse(registry.isAllocated(1))
        assertEquals(303L, registry.getBlasAddress(2))
        assertEquals(4, registry.getGeometryBase(2))
        assertEquals(2, registry.activeCount)
        assertEquals(3, registry.highWaterMark)
    }

    @Test
    fun rollbackAfterGrowthRestoresResourcesAndAllowsNextCommit() {
        val registry = PersistentLogicalSceneRegistry(2)
        registry.register(1L, 10L, 0)
        registry.beginTransaction()
        registry.register(2L, 20L, 2)
        registry.register(3L, 30L, 4)
        assertTrue(registry.capacity > 2)
        registry.rollbackTransaction()
        assertEquals(1, registry.activeCount)
        assertEquals(0, registry.getSlot(1L))
        assertEquals(-1, registry.getSlot(2L))
        registry.beginTransaction()
        val slot = registry.register(4L, 40L, 2)
        registry.commitTransaction()
        registry.beginTransaction()
        registry.unregister(4L)
        registry.rollbackTransaction()
        assertEquals(slot, registry.getSlot(4L))
        assertEquals(40L, registry.getBlasAddress(slot))
    }

    @Test
    fun replayIncludesEarliestRetainedRemovalAndDeduplicatesReusedSlot() {
        val log = CircularMutationLog(4)
        val registry = PersistentLogicalSceneRegistry(8, mutationLog = log)
        val ring = VersionedFrameRing(registry = registry, mutationLog = log)
        val dirty = IntArrayList()
        registry.register(1L, 10L, 0)
        ring.markSynced(0, log.globalRevision)
        registry.unregister(1L)
        registry.register(2L, 20L, 0)
        registry.register(3L, 30L, 2)
        registry.unregister(3L)
        assertTrue(ring.determineCatchUpSlots(0, dirty))
        assertEquals(listOf(0, 1), dirty.toList())
        ring.markSynced(0, log.globalRevision)
        assertTrue(ring.determineCatchUpSlots(0, dirty))
        assertTrue(dirty.isEmpty())
        registry.register(4L, 40L, 2)
        registry.unregister(4L)
        registry.register(5L, 50L, 2)
        registry.unregister(5L)
        registry.register(6L, 60L, 2)
        assertFalse(ring.determineCatchUpSlots(0, dirty))
        assertEquals(listOf(0, 1), dirty.toList())
    }

    @Test
    fun reclaimerClosesExactlyFullItemRingDuringShutdown() {
        val reclaimer = DeferredBlasReclaimer(maxPendingItems = 2)
        var closed = 0
        repeat(2) { reclaimer.defer(AutoCloseable { closed++ }) }
        reclaimer.close()
        assertEquals(2, closed)
        assertEquals(0, reclaimer.pendingCount)
        reclaimer.close()
        assertEquals(2, closed)
    }

    @Test
    fun reclaimerNeverClosesResourcesBeforeTheirCompletionToken() {
        val reclaimer = DeferredBlasReclaimer(maxPendingItems = 2)
        var closed = 0
        reclaimer.defer(AutoCloseable { closed++ })
        reclaimer.sealFrame(GpuCompletionToken(2L, 7L))
        assertFailsWith<IllegalArgumentException> {
            reclaimer.pollReclamations(GpuCompletionToken(1L, 100L))
        }
        assertEquals(0, reclaimer.pollReclamations(GpuCompletionToken(2L, 6L)))
        assertEquals(0, closed)
        assertEquals(1, reclaimer.pollReclamations(GpuCompletionToken(2L, 7L)))
        assertEquals(1, closed)
        reclaimer.close()
    }

    @Test
    fun reclaimerGrowsAndRetiresBatchOnLatestDeferredUse() {
        val reclaimer = DeferredBlasReclaimer(maxPendingItems = 2)
        var closed = 0
        reclaimer.defer(AutoCloseable { closed++ }, GpuCompletionToken(2L, 5L))
        reclaimer.defer(AutoCloseable { closed++ }, GpuCompletionToken(2L, 3L))
        reclaimer.defer(AutoCloseable { closed++ })
        reclaimer.sealFrame(GpuCompletionToken(2L, 1L))
        assertEquals(0, reclaimer.pollReclamations(GpuCompletionToken(2L, 4L)))
        assertEquals(3, reclaimer.pollReclamations(GpuCompletionToken(2L, 5L)))
        assertEquals(3, closed)
    }
}

package me.snowmii.lumina.engine.accel.ring

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.engine.accel.slot.LogicalSceneRegistry
import me.snowmii.lumina.engine.accel.slot.SlotMutation

/**
 * Triple-buffered frames-in-flight synchronization manager matching TLAS_RING_SIZE = 3.
 *
 * Tracks per-frame-slot synced revisions and orchestrates dirty slot catch-up replays
 * upon frame activation.
 */
internal class VersionedFrameRing(
    val ringSize: Int = DEFAULT_RING_SIZE,
    val registry: LogicalSceneRegistry,
    val mutationLog: CircularMutationLog = CircularMutationLog(),
    val replayEngine: DirtySlotReplayEngine = DirtySlotReplayEngine(mutationLog),
) {
    private val frameSlotRevisions = LongArray(ringSize) { -1L }

    fun lastRevision(ringSlot: Int): Long {
        require(ringSlot in 0 until ringSize) { "Invalid ringSlot: $ringSlot" }
        return frameSlotRevisions[ringSlot]
    }

    fun markSynced(ringSlot: Int, revision: Long) {
        require(ringSlot in 0 until ringSize) { "Invalid ringSlot: $ringSlot" }
        frameSlotRevisions[ringSlot] = revision
    }

    fun recordMutation(slot: Int, mutationType: SlotMutation): Long {
        return mutationLog.append(slot, mutationType)
    }

    /**
     * Determines dirty slots requiring catch-up synchronization for [ringSlot].
     *
     * @return true if incremental catch-up was performed, false if full resync was required.
     */
    fun determineCatchUpSlots(ringSlot: Int, outDirtySlots: IntArrayList): Boolean {
        require(ringSlot in 0 until ringSize) { "Invalid ringSlot: $ringSlot" }
        val lastRev = frameSlotRevisions[ringSlot]
        val targetRev = mutationLog.globalRevision
        return replayEngine.collectDirtySlots(lastRev, targetRev, registry, outDirtySlots)
    }

    fun invalidateRingSlot(ringSlot: Int) {
        require(ringSlot in 0 until ringSize) { "Invalid ringSlot: $ringSlot" }
        frameSlotRevisions[ringSlot] = -1L
    }

    fun invalidateAll() {
        frameSlotRevisions.fill(-1L)
    }

    fun clear() {
        invalidateAll()
        mutationLog.clear()
    }

    companion object {
        const val DEFAULT_RING_SIZE = 3
    }
}

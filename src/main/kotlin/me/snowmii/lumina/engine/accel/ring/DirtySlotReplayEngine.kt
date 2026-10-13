package me.snowmii.lumina.engine.accel.ring

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.engine.accel.slot.LogicalSceneRegistry
import me.snowmii.lumina.engine.accel.slot.LogicalSlotAllocator
import java.util.BitSet

/**
 * High-speed dirty slot replay engine that reconciles frames-in-flight with
 * scene mutations using zero steady-state heap allocations.
 */
internal class DirtySlotReplayEngine(
    val mutationLog: CircularMutationLog,
) {
    private val scratchBitSet = BitSet(LogicalSlotAllocator.MAX_CAPACITY_CEILING)

    /**
     * Reconciles dirty slots between [lastSyncedRevision] and [targetRevision].
     *
     * @param lastSyncedRevision the revision currently reflected in the active frame slot (-1L or 0L if invalid)
     * @param targetRevision the latest global mutation revision
     * @param registry the logical scene registry
     * @param outDirtySlots destination list for slots requiring re-upload
     * @return true if an incremental catch-up was performed, or false if a full resync fallback was required.
     */
    fun collectDirtySlots(
        lastSyncedRevision: Long,
        targetRevision: Long,
        registry: LogicalSceneRegistry,
        outDirtySlots: IntArrayList,
    ): Boolean {
        outDirtySlots.clear()

        // Fast exit for steady state
        if (lastSyncedRevision == targetRevision && lastSyncedRevision >= 0L) {
            return true
        }

        val delta = targetRevision - lastSyncedRevision
        val fullSyncRequired = lastSyncedRevision < 0L ||
            delta < 0L ||
            delta > mutationLog.capacity ||
            lastSyncedRevision + 1L < mutationLog.headRevision

        scratchBitSet.clear()

        if (fullSyncRequired) {
            registry.fillAllActiveSlots(scratchBitSet)
            var s = scratchBitSet.nextSetBit(0)
            while (s >= 0) {
                outDirtySlots.add(s)
                s = scratchBitSet.nextSetBit(s + 1)
            }
            return false
        } else {
            val mask = mutationLog.capacity - 1
            var r = lastSyncedRevision + 1
            while (r <= targetRevision) {
                val idx = (r and mask.toLong()).toInt()
                scratchBitSet.set(mutationLog.slots[idx])
                r++
            }
            var s = scratchBitSet.nextSetBit(0)
            while (s >= 0) {
                outDirtySlots.add(s)
                s = scratchBitSet.nextSetBit(s + 1)
            }
            return true
        }
    }
}

package me.snowmii.lumina.engine.accel.ring

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.engine.accel.slot.LogicalSceneRegistry
import me.snowmii.lumina.engine.accel.slot.LogicalSlotAllocator
import java.util.BitSet

internal class DirtySlotReplayEngine(
    val mutationLog: CircularMutationLog,
) {
    private val scratchBitSet = BitSet(LogicalSlotAllocator.MAX_CAPACITY_CEILING)

    fun collectDirtySlots(
        lastSyncedRevision: Long,
        targetRevision: Long,
        registry: LogicalSceneRegistry,
        outDirtySlots: IntArrayList,
    ): Boolean {
        outDirtySlots.clear()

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

package me.snowmii.lumina.engine.accel.slot

import it.unimi.dsi.fastutil.longs.LongSet
import me.snowmii.lumina.engine.accel.SceneAcceleration.CachedBlas
import java.util.BitSet

enum class SlotMutation {
    ADD,
    UPDATE,
    REMOVE
}

internal interface LogicalSceneRegistry {
    val capacity: Int
    val activeCount: Int
    val highWaterMark: Int
    val capacityRevision: Long
    val globalMutationRevision: Long
    val allocator: LogicalSlotAllocator

    fun getSlot(sectionKey: Long): Int

    fun register(sectionKey: Long, blas: CachedBlas): Int

    fun register(sectionKey: Long, blasAddress: Long, geometryBase: Int): Int

    fun unregister(sectionKey: Long): Int

    fun markDirty(slot: Int, mutationType: SlotMutation)

    fun isAllocated(slot: Int): Boolean

    fun getBlas(slot: Int): CachedBlas?

    fun getBlasAddress(slot: Int): Long

    fun getGeometryBase(slot: Int): Int

    fun residentKeys(): LongSet

    fun checkAndGrowIfNeeded(): Boolean

    fun fillAllActiveSlots(outBitSet: BitSet)

    fun clear()
}

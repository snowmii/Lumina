package me.snowmii.lumina.engine.accel.slot

import it.unimi.dsi.fastutil.longs.LongSet
import me.snowmii.lumina.engine.accel.SceneAcceleration.CachedBlas
import java.util.BitSet

enum class SlotMutation {
    ADD,
    UPDATE,
    REMOVE
}

/**
 * Bidirectional registry maintaining persistent mapping between 64-bit Minecraft
 * section keys and invariant logical slot indices `s in [0, capacity - 1]`.
 *
 * Tracks BLAS references, geometry bases, and mutation revisions.
 */
internal interface LogicalSceneRegistry {
    val capacity: Int
    val activeCount: Int
    val highWaterMark: Int
    val capacityRevision: Long
    val globalMutationRevision: Long
    val allocator: LogicalSlotAllocator

    /** Returns the persistent slot ID for [sectionKey], or -1 if not registered. */
    fun getSlot(sectionKey: Long): Int

    /** Registers or updates an in-place [blas] for [sectionKey]. */
    fun register(sectionKey: Long, blas: CachedBlas): Int

    /** Registers or updates raw [blasAddress] and [geometryBase] for [sectionKey]. */
    fun register(sectionKey: Long, blasAddress: Long, geometryBase: Int): Int

    /** Unregisters [sectionKey] and frees its logical slot. */
    fun unregister(sectionKey: Long): Int

    /** Marks slot [slot] as dirty with mutation type [mutationType]. */
    fun markDirty(slot: Int, mutationType: SlotMutation)

    /** Returns whether [slot] is currently allocated. */
    fun isAllocated(slot: Int): Boolean

    /** Returns the sectionKey mapped to slot [slot], or Long.MIN_VALUE if unallocated. */
    fun getSectionKey(slot: Int): Long

    /** Returns the [CachedBlas] associated with slot [slot], or null if unallocated. */
    fun getBlas(slot: Int): CachedBlas?

    /** Returns the 64-bit Vulkan device address of slot [slot]'s BLAS, or 0L if unallocated. */
    fun getBlasAddress(slot: Int): Long

    /** Returns the base geometry record index (`s * 2`) for slot [slot]. */
    fun getGeometryBase(slot: Int): Int

    /** Returns the content revision number for slot [slot]. */
    fun getRevision(slot: Int): Int

    /** Returns the set of currently resident section keys. */
    fun residentKeys(): LongSet

    /** Evaluates occupancy and triggers dynamic 1.5x capacity expansion if >= 90%. */
    fun checkAndGrowIfNeeded(): Boolean

    /** Populates [outBitSet] with all currently allocated slot indices. */
    fun fillAllActiveSlots(outBitSet: BitSet)

    /** Clears all registrations and resets allocator. */
    fun clear()
}

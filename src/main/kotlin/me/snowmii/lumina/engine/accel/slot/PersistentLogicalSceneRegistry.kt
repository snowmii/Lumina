package me.snowmii.lumina.engine.accel.slot

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.LongSet
import me.snowmii.lumina.engine.accel.SceneAcceleration.CachedBlas
import java.util.BitSet

/**
 * High-performance, unboxed FastUtil-backed implementation of [LogicalSceneRegistry].
 *
 * Maintains bidirectional mapping between 64-bit section coordinates and 0..capacity-1
 * slot indices with O(1) performance and zero steady-state heap churn.
 */
internal class PersistentLogicalSceneRegistry(
    initialCapacity: Int = LogicalSlotAllocator.DEFAULT_INITIAL_CAPACITY,
    override val allocator: LogicalSlotAllocator = BitSetLogicalSlotAllocator(initialCapacity),
    val mutationLog: me.snowmii.lumina.engine.accel.ring.CircularMutationLog? = null
) : LogicalSceneRegistry {

    private val sectionToSlot = Long2IntOpenHashMap(initialCapacity).apply {
        defaultReturnValue(-1)
    }

    private var slotToSection = LongArray(allocator.capacity) { SENTINEL_KEY }
    private var slotBlas = arrayOfNulls<CachedBlas>(allocator.capacity)
    private var slotBlasAddress = LongArray(allocator.capacity)
    private var slotGeometryBase = IntArray(allocator.capacity)
    private var slotRevision = IntArray(allocator.capacity)

    private var transactionActive = false
    private val savedSlots = BitSet(LogicalSlotAllocator.MAX_CAPACITY_CEILING)
    private var savedSection = LongArray(allocator.capacity)
    private var savedBlas = arrayOfNulls<CachedBlas>(allocator.capacity)
    private var savedAddress = LongArray(allocator.capacity)
    private var savedGeometryBase = IntArray(allocator.capacity)
    private var savedRevision = IntArray(allocator.capacity)
    private val savedAllocated = BitSet(LogicalSlotAllocator.MAX_CAPACITY_CEILING)

    fun beginTransaction() {
        check(!transactionActive) { "logical scene transaction already active" }
        transactionActive = true
    }

    fun commitTransaction() {
        clearTransaction()
    }

    /** Restore only changed slots; resident keys retain their original physical indices. */
    fun rollbackTransaction() {
        var slot = savedSlots.nextSetBit(0)
        while (slot >= 0) {
            if (allocator.isAllocated(slot)) sectionToSlot.remove(slotToSection[slot])
            allocator.free(slot)
            slot = savedSlots.nextSetBit(slot + 1)
        }
        slot = savedSlots.nextSetBit(0)
        while (slot >= 0) {
            slotToSection[slot] = savedSection[slot]
            slotBlas[slot] = savedBlas[slot]
            slotBlasAddress[slot] = savedAddress[slot]
            slotGeometryBase[slot] = savedGeometryBase[slot]
            slotRevision[slot] = savedRevision[slot]
            if (savedAllocated.get(slot)) {
                allocator.reserve(slot)
                sectionToSlot.put(savedSection[slot], slot)
            }
            // Keep mutation revisions monotonic; callers invalidate GPU replicas on rollback.
            markDirty(slot, SlotMutation.UPDATE)
            slot = savedSlots.nextSetBit(slot + 1)
        }
        clearTransaction()
    }

    private fun saveSlot(slot: Int, allocated: Boolean) {
        if (!transactionActive || savedSlots.get(slot)) return
        savedSlots.set(slot)
        savedAllocated.set(slot, allocated)
        savedSection[slot] = slotToSection[slot]
        savedBlas[slot] = slotBlas[slot]
        savedAddress[slot] = slotBlasAddress[slot]
        savedGeometryBase[slot] = slotGeometryBase[slot]
        savedRevision[slot] = slotRevision[slot]
    }

    private fun clearTransaction() {
        var slot = savedSlots.nextSetBit(0)
        while (slot >= 0) {
            savedBlas[slot] = null
            slot = savedSlots.nextSetBit(slot + 1)
        }
        savedSlots.clear()
        savedAllocated.clear()
        transactionActive = false
    }

    override var capacityRevision: Long = 1L
        private set

    override var globalMutationRevision: Long = 0L
        private set

    override val capacity: Int get() = allocator.capacity
    override val activeCount: Int get() = allocator.activeCount
    override val highWaterMark: Int get() = allocator.highWaterMark

    override fun getSlot(sectionKey: Long): Int = sectionToSlot.get(sectionKey)

    override fun isAllocated(slot: Int): Boolean = allocator.isAllocated(slot)

    override fun getSectionKey(slot: Int): Long {
        require(slot in 0 until capacity) { "Slot $slot out of bounds [0, $capacity)" }
        return slotToSection[slot]
    }

    override fun getBlas(slot: Int): CachedBlas? {
        return if (slot in 0 until capacity) slotBlas[slot] else null
    }

    override fun getBlasAddress(slot: Int): Long {
        require(slot in 0 until capacity) { "Slot $slot out of bounds [0, $capacity)" }
        return slotBlasAddress[slot]
    }

    override fun getGeometryBase(slot: Int): Int {
        require(slot in 0 until capacity) { "Slot $slot out of bounds [0, $capacity)" }
        return slotGeometryBase[slot]
    }

    override fun getRevision(slot: Int): Int {
        require(slot in 0 until capacity) { "Slot $slot out of bounds [0, $capacity)" }
        return slotRevision[slot]
    }

    override fun residentKeys(): LongSet = sectionToSlot.keys

    override fun register(sectionKey: Long, blas: CachedBlas): Int {
        return registerInternal(sectionKey, blas, blas.address, 0)
    }

    override fun register(sectionKey: Long, blasAddress: Long, geometryBase: Int): Int {
        return registerInternal(sectionKey, null, blasAddress, geometryBase)
    }

    private fun registerInternal(
        sectionKey: Long,
        blas: CachedBlas?,
        blasAddress: Long,
        geometryBase: Int
    ): Int {
        val existingSlot = sectionToSlot.get(sectionKey)
        if (existingSlot >= 0) {
            saveSlot(existingSlot, true)
            slotBlas[existingSlot] = blas
            slotBlasAddress[existingSlot] = blasAddress
            slotGeometryBase[existingSlot] = if (blas != null) existingSlot * PagedGeometryTable.MAX_SECTION_GEOMETRIES else geometryBase
            slotRevision[existingSlot]++
            markDirty(existingSlot, SlotMutation.UPDATE)
            return existingSlot
        }

        checkAndGrowIfNeeded()

        val slot = allocator.allocate()
        check(slot >= 0) { "Slot allocation failed: registry full at capacity $capacity" }
        saveSlot(slot, false)

        sectionToSlot.put(sectionKey, slot)
        slotToSection[slot] = sectionKey
        slotBlas[slot] = blas
        slotBlasAddress[slot] = blasAddress
        slotGeometryBase[slot] = if (blas != null) slot * PagedGeometryTable.MAX_SECTION_GEOMETRIES else geometryBase
        slotRevision[slot] = 1

        markDirty(slot, SlotMutation.ADD)

        checkAndGrowIfNeeded()

        return slot
    }

    override fun unregister(sectionKey: Long): Int {
        val slot = sectionToSlot.get(sectionKey)
        if (slot >= 0) {
            saveSlot(slot, true)
            sectionToSlot.remove(sectionKey)
            slotToSection[slot] = SENTINEL_KEY
            slotBlas[slot] = null
            slotBlasAddress[slot] = 0L
            slotGeometryBase[slot] = 0
            slotRevision[slot]++
            markDirty(slot, SlotMutation.REMOVE)
            allocator.free(slot)
        }
        return slot
    }

    override fun markDirty(slot: Int, mutationType: SlotMutation) {
        if (mutationLog != null) {
            globalMutationRevision = mutationLog.append(slot, mutationType)
        } else {
            globalMutationRevision++
        }
    }

    override fun checkAndGrowIfNeeded(): Boolean {
        if (allocator.shouldGrow) {
            val nextCap = allocator.nextGrownCapacity()
            if (nextCap > allocator.capacity) {
                growCapacity(nextCap)
                return true
            }
        }
        return false
    }

    private fun growCapacity(newCapacity: Int) {
        val oldCapacity = allocator.capacity
        allocator.grow(newCapacity)

        slotToSection = slotToSection.copyOf(newCapacity).also {
            for (i in oldCapacity until newCapacity) it[i] = SENTINEL_KEY
        }
        slotBlas = slotBlas.copyOf(newCapacity)
        slotBlasAddress = slotBlasAddress.copyOf(newCapacity)
        slotGeometryBase = slotGeometryBase.copyOf(newCapacity)
        slotRevision = slotRevision.copyOf(newCapacity)
        savedSection = savedSection.copyOf(newCapacity)
        savedBlas = savedBlas.copyOf(newCapacity)
        savedAddress = savedAddress.copyOf(newCapacity)
        savedGeometryBase = savedGeometryBase.copyOf(newCapacity)
        savedRevision = savedRevision.copyOf(newCapacity)

        capacityRevision++
    }

    override fun fillAllActiveSlots(outBitSet: BitSet) {
        allocator.forEachAllocated { slot ->
            outBitSet.set(slot)
        }
    }

    override fun clear() {
        clearTransaction()
        sectionToSlot.clear()
        slotToSection.fill(SENTINEL_KEY)
        slotBlas.fill(null)
        slotBlasAddress.fill(0L)
        slotGeometryBase.fill(0)
        slotRevision.fill(0)
        allocator.clear()
        globalMutationRevision = 0L
    }

    companion object {
        const val SENTINEL_KEY = Long.MIN_VALUE
    }
}

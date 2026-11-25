package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import java.util.BitSet

internal class SectionSlots(initialCapacity: Int) {
    private class Undo(
        val slot: Int, val key: Long, val incarnation: Long, val blas: SceneAcceleration.CachedBlas?,
        val address: Long, val allocated: Boolean,
    )

    private var keys = LongArray(initialCapacity.coerceIn(1, MAX_CAPACITY))
    private var incarnations = LongArray(keys.size)
    private var blases = arrayOfNulls<SceneAcceleration.CachedBlas>(keys.size)
    private var addresses = LongArray(keys.size)
    private var touchedFrames = LongArray(keys.size)
    private val allocated = BitSet(keys.size)
    private val keyToSlot = Long2IntOpenHashMap().apply { defaultReturnValue(-1) }
    private var nextFree = 0
    private var undo: ArrayList<Undo>? = null
    private var savedCapacity = 0
    private var savedNextFree = 0
    val changed = BitSet()
    val capacity: Int get() = keys.size
    val activeCount: Int get() = keyToSlot.size
    var highWaterMark = 0
        private set

    fun beginTransaction() {
        check(undo == null)
        undo = ArrayList()
        savedCapacity = capacity
        savedNextFree = nextFree
    }

    fun commitTransaction() { undo = null }

    fun rollbackTransaction() {
        val log = requireNotNull(undo)
        for (i in log.indices.reversed()) {
            val entry = log[i]
            val slot = entry.slot
            if (allocated[slot]) keyToSlot.remove(keys[slot])
            keys[slot] = entry.key
            incarnations[slot] = entry.incarnation
            blases[slot] = entry.blas
            addresses[slot] = entry.address
            allocated[slot] = entry.allocated
            if (entry.allocated) keyToSlot.put(entry.key, slot)
            changed.set(slot)
        }
        if (capacity != savedCapacity) resize(savedCapacity)
        nextFree = savedNextFree
        highWaterMark = allocated.length()
        undo = null
    }

    fun getSlot(key: Long): Int = keyToSlot.get(key)
    fun isAllocated(slot: Int): Boolean = allocated[slot]
    fun sectionKey(slot: Int): Long = keys[slot]
    fun getBlas(slot: Int): SceneAcceleration.CachedBlas? = blases[slot]
    fun getBlasAddress(slot: Int): Long = addresses[slot]

    fun touch(slot: Int, frame: Long) { touchedFrames[slot] = frame }

    fun touchedFrame(key: Long): Long {
        val slot = getSlot(key)
        return if (slot < 0) 0L else touchedFrames[slot]
    }

    fun identity(slot: Int): SectionIdentity? =
        if (slot in 0 until capacity && allocated[slot]) SectionIdentity(keys[slot], incarnations[slot]) else null

    fun holds(identity: SectionIdentity): Boolean = holds(identity.key, identity.incarnation)

    fun holds(key: Long, incarnation: Long): Boolean {
        val slot = getSlot(key)
        return slot >= 0 && incarnations[slot] == incarnation
    }

    fun register(key: Long, blas: SceneAcceleration.CachedBlas): Int {
        val slot = getSlot(key)
        check(slot >= 0) { "section $key has no slot" }
        record(slot)
        blases[slot] = blas
        addresses[slot] = blas.address
        return slot
    }

    fun register(key: Long, address: Long, incarnation: Long = 0L): Int {
        var slot = getSlot(key)
        if (slot < 0) {
            slot = allocated.nextClearBit(nextFree)
            if (slot >= capacity) grow()
            record(slot)
            allocated.set(slot)
            nextFree = slot + 1
            keyToSlot.put(key, slot)
            keys[slot] = key
            touchedFrames[slot] = 0L
            highWaterMark = maxOf(highWaterMark, slot + 1)
        } else {
            record(slot)
        }
        incarnations[slot] = incarnation
        blases[slot] = null
        addresses[slot] = address
        return slot
    }

    fun unregister(key: Long) {
        val slot = keyToSlot.get(key)
        if (slot < 0) return
        record(slot)
        keyToSlot.remove(key)
        allocated.clear(slot)
        nextFree = minOf(nextFree, slot)
        blases[slot] = null
        addresses[slot] = 0L
        highWaterMark = allocated.length()
    }

    fun clear() {
        check(undo == null)
        keyToSlot.clear()
        allocated.clear()
        blases.fill(null)
        addresses.fill(0L)
        nextFree = 0
        highWaterMark = 0
        changed.clear()
    }

    private fun record(slot: Int) {
        changed.set(slot)
        undo?.add(Undo(slot, keys[slot], incarnations[slot], blases[slot], addresses[slot], allocated[slot]))
    }

    private fun grow() {
        check(capacity < MAX_CAPACITY) { "section slot capacity exhausted" }
        resize(minOf(MAX_CAPACITY, maxOf(capacity + 1, capacity * 3 / 2)))
    }

    private fun resize(size: Int) {
        keys = keys.copyOf(size)
        incarnations = incarnations.copyOf(size)
        blases = blases.copyOf(size)
        addresses = addresses.copyOf(size)
        touchedFrames = touchedFrames.copyOf(size)
    }

    companion object {
        const val MAX_CAPACITY = 131072
    }
}

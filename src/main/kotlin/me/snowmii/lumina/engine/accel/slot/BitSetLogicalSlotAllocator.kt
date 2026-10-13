package me.snowmii.lumina.engine.accel.slot

import java.util.BitSet

/**
 * Standard implementation of [LogicalSlotAllocator] backed by [java.util.BitSet].
 * Provides amortized O(1) allocation and deallocation using a moving searchHint cursor.
 */
class BitSetLogicalSlotAllocator(
    initialCapacity: Int = LogicalSlotAllocator.DEFAULT_INITIAL_CAPACITY
) : LogicalSlotAllocator {

    override var capacity: Int = initialCapacity
        private set

    override var activeCount: Int = 0
        private set

    override var highWaterMark: Int = 0
        private set

    private val bitSet = BitSet(initialCapacity)
    private var searchHint: Int = 0

    init {
        require(initialCapacity in 1..LogicalSlotAllocator.MAX_CAPACITY_CEILING)
    }

    override fun reserve(slot: Int) {
        require(slot in 0 until capacity)
        if (bitSet.get(slot)) return
        bitSet.set(slot)
        activeCount++
        highWaterMark = maxOf(highWaterMark, slot + 1)
    }

    override fun allocate(): Int {
        if (activeCount >= capacity) return -1
        var slot = bitSet.nextClearBit(searchHint)
        if (slot >= capacity) {
            if (searchHint > 0) {
                slot = bitSet.nextClearBit(0)
            }
            if (slot >= capacity) return -1
        }
        bitSet.set(slot)
        activeCount++
        searchHint = slot + 1
        if (slot + 1 > highWaterMark) {
            highWaterMark = slot + 1
        }
        return slot
    }

    override fun free(slot: Int) {
        require(slot in 0 until capacity) { "Slot $slot out of bounds [0, $capacity)" }
        if (bitSet.get(slot)) {
            bitSet.clear(slot)
            activeCount--
            if (slot < searchHint) {
                searchHint = slot
            }
            if (slot + 1 == highWaterMark) {
                recomputeHighWaterMark()
            }
        }
    }

    override fun isAllocated(slot: Int): Boolean {
        return slot in 0 until capacity && bitSet.get(slot)
    }

    override fun grow(newCapacity: Int) {
        require(newCapacity > capacity) { "newCapacity ($newCapacity) must be greater than current capacity ($capacity)" }
        require(newCapacity <= LogicalSlotAllocator.MAX_CAPACITY_CEILING)
        this.capacity = newCapacity
    }

    override fun forEachAllocated(action: (Int) -> Unit) {
        var slot = bitSet.nextSetBit(0)
        while (slot in 0 until capacity) {
            action(slot)
            slot = bitSet.nextSetBit(slot + 1)
        }
    }

    override fun clear() {
        bitSet.clear()
        activeCount = 0
        searchHint = 0
        highWaterMark = 0
    }

    private fun recomputeHighWaterMark() {
        val prev = bitSet.previousSetBit(capacity - 1)
        highWaterMark = if (prev >= 0) prev + 1 else 0
    }
}

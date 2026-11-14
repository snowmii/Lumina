package me.snowmii.lumina.engine.accel.slot

interface LogicalSlotAllocator {
    val capacity: Int
    val activeCount: Int
    val occupancyRate: Float get() = if (capacity > 0) activeCount.toFloat() / capacity.toFloat() else 0f
    val shouldGrow: Boolean get() = occupancyRate >= OCCUPANCY_THRESHOLD
    val highWaterMark: Int

    fun allocate(): Int

    fun reserve(slot: Int)

    fun free(slot: Int)

    fun isAllocated(slot: Int): Boolean

    fun grow(newCapacity: Int)

    fun forEachAllocated(action: (Int) -> Unit)

    fun clear()

    fun nextGrownCapacity(): Int = minOf(maxOf(capacity + 1, (capacity * GROWTH_FACTOR).toInt()), MAX_CAPACITY_CEILING)

    companion object {
        const val DEFAULT_INITIAL_CAPACITY = 8192
        const val GROWTH_FACTOR = 1.5
        const val OCCUPANCY_THRESHOLD = 0.90f
        const val MAX_CAPACITY_CEILING = 65536
    }
}

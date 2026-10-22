package me.snowmii.lumina.engine.accel.slot

/**
 * Manages persistent logical slot indices in the range `[0, capacity - 1]`.
 * Decouples physical buffer layout from residency ordering, ensuring invariant
 * slot indices across player movement, chunk streaming, and block edits.
 */
interface LogicalSlotAllocator {
    /** The total number of addressable slots. */
    val capacity: Int

    /** The number of currently allocated active slots. */
    val activeCount: Int

    /** Current occupancy rate in `[0.0, 1.0]`. */
    val occupancyRate: Float get() = if (capacity > 0) activeCount.toFloat() / capacity.toFloat() else 0f

    /** Whether occupancy has reached the threshold to trigger dynamic growth. */
    val shouldGrow: Boolean get() = occupancyRate >= OCCUPANCY_THRESHOLD

    /** The highest allocated slot index + 1, or 0 if empty. */
    val highWaterMark: Int

    /**
     * Allocates an available slot index in `[0, capacity - 1]`.
     * @return The allocated slot index, or -1 if the allocator is at capacity.
     */
    fun allocate(): Int

    /** Restores an exact logical slot during transaction rollback. */
    fun reserve(slot: Int)

    /**
     * Frees a previously allocated slot, making it immediately available for reuse.
     * @param slot The slot index to release.
     * @throws IllegalArgumentException if the slot is out of bounds.
     */
    fun free(slot: Int)

    /**
     * Checks whether the specified slot index is currently allocated.
     */
    fun isAllocated(slot: Int): Boolean

    /**
     * Expands the allocator capacity to [newCapacity].
     * @throws IllegalArgumentException if [newCapacity] <= [capacity].
     */
    fun grow(newCapacity: Int)

    /**
     * Iterates over all currently allocated slot indices without heap allocation.
     */
    fun forEachAllocated(action: (Int) -> Unit)

    /** Resets the allocator, freeing all slots. */
    fun clear()

    /** Computes the next grown capacity based on the expansion multiplier. */
    fun nextGrownCapacity(): Int = minOf(maxOf(capacity + 1, (capacity * GROWTH_FACTOR).toInt()), MAX_CAPACITY_CEILING)

    companion object {
        const val DEFAULT_INITIAL_CAPACITY = 8192
        const val GROWTH_FACTOR = 1.5
        const val OCCUPANCY_THRESHOLD = 0.90f
        const val MAX_CAPACITY_CEILING = 65536
    }
}

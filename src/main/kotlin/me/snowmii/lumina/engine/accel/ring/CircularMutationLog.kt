package me.snowmii.lumina.engine.accel.ring

import me.snowmii.lumina.engine.accel.slot.SlotMutation

/**
 * High-performance, zero-allocation circular mutation log for slot change tracking.
 *
 * Backed by flat primitive arrays sized to a power-of-two. Tracks monotonic revisions
 * allowing frames-in-flight to replay only mutated slots since their previous execution.
 */
class CircularMutationLog(val capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity > 0 && (capacity and (capacity - 1)) == 0) {
            "capacity must be a positive power of two: $capacity"
        }
    }

    private val mask = capacity - 1
    val slots = IntArray(capacity)
    val revisions = LongArray(capacity)
    val types = ByteArray(capacity)

    var globalRevision: Long = 0L
        private set

    var headRevision: Long = 1L
        private set

    /**
     * Appends a slot mutation to the log with zero heap allocation.
     * @return The newly assigned monotonic revision.
     */
    fun append(slot: Int, mutationType: SlotMutation): Long {
        val rev = ++globalRevision
        val idx = (rev and mask.toLong()).toInt()
        slots[idx] = slot
        revisions[idx] = rev
        types[idx] = mutationType.ordinal.toByte()
        if (rev - headRevision >= capacity) {
            headRevision = rev - capacity + 1
        }
        return rev
    }

    fun clear() {
        globalRevision = 0L
        headRevision = 1L
        slots.fill(0)
        revisions.fill(0L)
        types.fill(0)
    }

    companion object {
        const val DEFAULT_CAPACITY = 4096
    }
}

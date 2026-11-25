package me.snowmii.lumina.vk

import java.util.ArrayDeque

class TokenRingAllocator(private val capacity: Long) {
    private val live = ArrayDeque<Segment>()
    private val pending = ArrayList<Segment>()
    private var head = 0L
    private var batchStart = 0L
    private var lastSealed: GpuCompletionToken? = null

    init {
        require(capacity > 0L) { "capacity must be positive" }
    }

    @Synchronized
    fun allocate(size: Long, alignment: Long): Range {
        require(size > 0L && size <= capacity) { "invalid ring allocation size" }
        require(alignment > 0L && alignment and (alignment - 1L) == 0L) {
            "alignment must be a positive power of two"
        }
        if (pending.isEmpty()) batchStart = head
        if (live.isEmpty()) head = 0L
        val tail = if (live.isEmpty()) capacity else live.first.offset
        var offset = VulkanMemory.alignUp(head, alignment)
        if (head >= tail) {
            if (offset > capacity - size) {
                offset = 0L
                if (live.isNotEmpty() && size > tail) throw exhausted(size)
            }
        } else if (offset + size > tail) {
            throw exhausted(size)
        }
        val segment = Segment(offset)
        live.addLast(segment)
        pending.add(segment)
        head = offset + size
        return Range(offset, size)
    }

    @Synchronized
    fun seal(token: GpuCompletionToken) {
        check(pending.isNotEmpty()) { "No pending ring allocations" }
        val previous = lastSealed
        require(previous == null || token >= previous) { "Completion tokens must be sealed in submission order" }
        for (segment in pending) segment.token = token
        pending.clear()
        lastSealed = token
    }

    @Synchronized
    fun reclaim(completed: GpuCompletionToken) {
        while (live.isNotEmpty()) {
            val token = live.first.token ?: break
            if (token > completed) break
            live.removeFirst()
        }
        if (live.isEmpty()) head = 0L
    }

    @Synchronized
    fun abortPending() {
        if (pending.isEmpty()) return
        for (index in pending.indices.reversed()) {
            check(live.removeLast() === pending[index]) { "Ring pending order corrupted" }
        }
        pending.clear()
        head = if (live.isEmpty()) 0L else batchStart
    }

    fun capacity(): Long = capacity

    @Synchronized
    fun isEmpty(): Boolean = live.isEmpty()

    @Synchronized
    fun hasPending(): Boolean = pending.isNotEmpty()

    @Synchronized
    fun liveBytes(): Long {
        if (live.isEmpty()) return 0L
        val tail = live.first.offset
        return if (head > tail) head - tail else capacity - tail + head
    }

    private fun exhausted(size: Long): IllegalStateException =
        GpuMemoryExhaustedException("Ring exhausted for $size bytes; wait for completion or grow arena")

    @JvmRecord
    data class Range(val offset: Long, val size: Long)

    private class Segment(val offset: Long) {
        var token: GpuCompletionToken? = null
    }
}

package me.snowmii.lumina.engine.accel

import me.snowmii.vklib.api.BufferRange
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.GpuCompletionToken
import me.snowmii.vklib.api.VulkanMemory
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDevice
import java.util.TreeMap

/** CPU-side first-fit planner used by persistent and epoch GPU arenas. */
internal class FirstFitSuballocator(val capacity: Long) {
    @ConsistentCopyVisibility
    data class Allocation internal constructor(val offset: Long, val size: Long)

    private val free = TreeMap<Long, Long>().apply { put(0L, capacity) }
    private val live = HashSet<Allocation>()

    init {
        require(capacity > 0L) { "capacity must be positive" }
    }

    fun allocate(size: Long, alignment: Long = 1L): Allocation? {
        require(size > 0L) { "size must be positive" }
        require(alignment > 0L && alignment and (alignment - 1L) == 0L) { "alignment must be a power of two" }
        for ((start, available) in free) {
            val aligned = alignUp(start, alignment)
            val padding = aligned - start
            if (padding > available - size) continue
            free.remove(start)
            if (padding > 0L) free[start] = padding
            val end = aligned + size
            val tail = start + available - end
            if (tail > 0L) free[end] = tail
            return Allocation(aligned, size).also(live::add)
        }
        return null
    }

    fun free(allocation: Allocation) {
        check(live.remove(allocation)) { "allocation is not live" }
        var start = allocation.offset
        var size = allocation.size
        val lower = free.floorEntry(start)
        if (lower != null && lower.key + lower.value == start) {
            start = lower.key
            size += lower.value
            free.remove(lower.key)
        }
        val upper = free.ceilingEntry(start)
        if (upper != null && start + size == upper.key) {
            size += upper.value
            free.remove(upper.key)
        }
        free[start] = size
    }

    fun liveBytes(): Long = live.sumOf(Allocation::size)
    fun freeBytes(): Long = capacity - liveBytes()

    private fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) and -alignment
}

/** Lazily-grown device-buffer chunks with first-fit logical ranges. */
internal class GpuBufferArena(
    private val device: VkDevice,
    private val physicalDevice: VkPhysicalDevice,
    private val chunkBytes: Long,
    private val usage: Int,
    private val deviceAddress: Boolean,
    private val maxReservedBytes: Long = Long.MAX_VALUE,
) : AutoCloseable {
    private val chunks = ArrayList<Chunk>()

    init {
        require(chunkBytes > 0L) { "chunkBytes must be positive" }
        require(maxReservedBytes >= chunkBytes) { "maxReservedBytes must fit one chunk" }
    }

    fun allocate(size: Long, alignment: Long = 1L): Slice {
        require(size > 0L) { "size must be positive" }
        for (chunk in chunks) {
            chunk.allocator.allocate(size, alignment)?.let { return Slice(chunk, it) }
        }
        val capacity = maxOf(chunkBytes, VulkanMemory.alignUp(size, alignment))
        check(reservedBytes() <= maxReservedBytes - capacity) {
            "GPU arena exhausted: requested=$size live=${liveBytes()} reserved=${reservedBytes()} cap=$maxReservedBytes"
        }
        val chunk = Chunk(
            DeviceBuffer.createDeviceLocal(device, physicalDevice, capacity, usage, deviceAddress),
            FirstFitSuballocator(capacity),
        )
        chunks += chunk
        return Slice(chunk, requireNotNull(chunk.allocator.allocate(size, alignment)))
    }

    fun liveBytes(): Long = chunks.sumOf { it.allocator.liveBytes() }
    fun reservedBytes(): Long = chunks.sumOf { it.buffer.size() }

    override fun close() {
        check(liveBytes() == 0L) { "GPU arena still has ${liveBytes()} live bytes" }
        chunks.forEach { it.buffer.destroy(device) }
        chunks.clear()
    }

    internal inner class Slice internal constructor(
        private val chunk: Chunk,
        private val allocation: FirstFitSuballocator.Allocation,
    ) : AutoCloseable {
        private var live = true
        val size: Long get() = allocation.size
        val offset: Long get() = allocation.offset
        val buffer: DeviceBuffer get() = chunk.buffer
        val handle: Long get() = chunk.buffer.handle()
        fun handle(): Long = handle
        fun deviceAddress(@Suppress("UNUSED_PARAMETER") device: VkDevice): Long = deviceAddress()
        fun destroy(@Suppress("UNUSED_PARAMETER") device: VkDevice) = close()
        val range: BufferRange get() {
            check(live) { "GPU arena slice is closed" }
            return BufferRange(chunk.buffer, allocation.offset, allocation.size)
        }

        fun deviceAddress(): Long {
            check(live) { "GPU arena slice is closed" }
            return chunk.buffer.deviceAddress(device) + allocation.offset
        }

        override fun close() {
            if (!live) return
            live = false
            chunk.allocator.free(allocation)
        }
    }

    internal class Chunk(
        val buffer: DeviceBuffer,
        val allocator: FirstFitSuballocator,
    )
}

internal enum class TransientClass { STAGING, EXPANDED_VERTICES, METADATA, AS_STORAGE, INSTANCES, SCRATCH }

/** Fixed ring admission. Busy slots defer work; callers never wait for GPU progress. */
class CompletionRing(private val size: Int) {
    private val lastUse = arrayOfNulls<GpuCompletionToken>(size)
    private var cursor = -1
    var deferrals: Long = 0
        private set

    init { require(size > 1) { "completion ring needs at least two slots" } }

    fun acquire(completed: GpuCompletionToken, protectedSlot: Int = -1): Int? {
        repeat(size) { step ->
            val slot = (cursor + 1 + step) % size
            if (slot != protectedSlot && (lastUse[slot]?.let { it <= completed } != false)) {
                cursor = slot
                return slot
            }
        }
        deferrals++
        return null
    }

    fun markUsed(slot: Int, token: GpuCompletionToken) {
        require(slot in lastUse.indices) { "invalid ring slot $slot" }
        val previous = lastUse[slot]
        if (previous == null || previous < token) lastUse[slot] = token
    }
}

/** Full-accounting planner. One allocation cannot silently escape frame budget. */
internal class TransientArenaPlanner(private val capacity: Long) {
    data class Reservation(val kind: TransientClass, val offset: Long, val size: Long)
    data class Batch(val reservations: List<Reservation>, val bytes: Long)

    private val allocator = FirstFitSuballocator(capacity)
    private val pending = ArrayList<Pair<Reservation, FirstFitSuballocator.Allocation>>()
    private val inFlight = ArrayDeque<Pair<GpuCompletionToken, List<FirstFitSuballocator.Allocation>>>()

    fun reserve(kind: TransientClass, size: Long, alignment: Long = 1L): Reservation {
        val allocation = allocator.allocate(size, alignment)
            ?: error("transient arena exhausted: requested=$size live=${allocator.liveBytes()} capacity=$capacity")
        return Reservation(kind, allocation.offset, allocation.size).also { pending += it to allocation }
    }

    fun seal(token: GpuCompletionToken): Batch {
        val reservations = pending.map(Pair<Reservation, *>::first)
        val allocations = pending.map(Pair<*, FirstFitSuballocator.Allocation>::second)
        pending.clear()
        if (allocations.isNotEmpty()) inFlight += token to allocations
        return Batch(reservations, reservations.sumOf(Reservation::size))
    }

    fun abort() {
        pending.forEach { allocator.free(it.second) }
        pending.clear()
    }

    fun reclaim(completed: GpuCompletionToken) {
        while (inFlight.firstOrNull()?.first?.let { it <= completed } == true) {
            inFlight.removeFirst().second.forEach(allocator::free)
        }
    }

    fun liveBytes(): Long = allocator.liveBytes()
}

/** CPU-testable token-keyed free list mirroring VulkanContext retirement. */
internal class TokenFreeList {
    private var contextId: Long? = null
    private var completedValue = -1L
    private val pending = TreeMap<Long, MutableList<() -> Unit>>()

    @Synchronized
    fun retire(token: GpuCompletionToken, free: () -> Unit) {
        requireContext(token)
        pending.getOrPut(token.value()) { ArrayList() } += free
    }

    @Synchronized
    fun collect(completed: GpuCompletionToken) {
        requireContext(completed)
        completedValue = maxOf(completedValue, completed.value())
        val ready = pending.headMap(completedValue, true).values.flatten()
        pending.headMap(completedValue, true).clear()
        ready.forEach { it() }
    }

    private fun requireContext(token: GpuCompletionToken) {
        val expected = contextId
        require(expected == null || expected == token.contextId()) { "completion token belongs to another context" }
        contextId = token.contextId()
    }

    @Synchronized
    fun size(): Int = pending.values.sumOf(List<*>::size)
}

/** Resource freed only after every CPU snapshot drops it and its last GPU use completes. */
internal abstract class SnapshotResource(initialToken: GpuCompletionToken) {
    private var references = 0
    private var lastUse = initialToken
    private var retirementQueued = false

    @Synchronized
    fun retain() {
        check(!retirementQueued) { "resource is already retired" }
        references++
    }

    @Synchronized
    fun markUsed(token: GpuCompletionToken) {
        check(!retirementQueued) { "resource is already retired" }
        if (lastUse < token) lastUse = token
    }

    @Synchronized
    fun release(freeList: TokenFreeList) {
        check(references > 0) { "resource has no snapshot reference" }
        references--
        if (references != 0) return
        retirementQueued = true
        freeList.retire(lastUse, ::destroyResource)
    }

    protected abstract fun destroyResource()
}

/** Immutable section-key to resource value. Owner and pins hold independent CPU references. */
internal class SceneSnapshot<R : SnapshotResource>(sections: Map<Long, R>) {
    val sections: Map<Long, R> = HashMap(sections)
    private var ownerLive = true

    init {
        for (res in this.sections.values) res.retain()
    }

    fun markUsed(token: GpuCompletionToken) {
        for (res in sections.values) res.markUsed(token)
    }

    fun pin(): Pin<R> {
        check(ownerLive) { "snapshot owner was released" }
        for (res in sections.values) res.retain()
        return Pin(sections)
    }

    fun release(freeList: TokenFreeList) {
        check(ownerLive) { "snapshot owner was already released" }
        ownerLive = false
        for (res in sections.values) res.release(freeList)
    }

    class Pin<R : SnapshotResource> internal constructor(private val sections: Map<Long, R>) {
        private var live = true

        @Synchronized
        fun markSubmitted(token: GpuCompletionToken) {
            check(live) { "snapshot pin is closed" }
            for (res in sections.values) res.markUsed(token)
        }

        @Synchronized
        fun close(freeList: TokenFreeList) {
            if (!live) return
            live = false
            for (res in sections.values) res.release(freeList)
        }
    }
}

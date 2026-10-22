package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.vk.BufferRange
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDevice
import java.util.Collections
import java.util.IdentityHashMap
import java.util.TreeMap
import java.util.TreeSet

/** Size-indexed best-fit planner used by persistent and epoch GPU arenas. */
internal class BestFitSuballocator(val capacity: Long) {
    @ConsistentCopyVisibility
    data class Allocation internal constructor(val offset: Long, val size: Long)

    private val free = TreeMap<Long, Long>()
    private val freeBySize = TreeMap<Long, TreeSet<Long>>()
    // Aligned offsets and repeated sizes collide badly under Allocation's value hash.
    // Identity also prevents a stale or foreign allocation from freeing a reused range.
    private val live = Collections.newSetFromMap(IdentityHashMap<Allocation, Boolean>())
    private var allocatedBytes = 0L

    init {
        require(capacity > 0L) { "capacity must be positive" }
        addFreeRange(0L, capacity)
    }

    fun allocate(size: Long, alignment: Long = 1L): Allocation? {
        require(size > 0L) { "size must be positive" }
        require(alignment > 0L && alignment and (alignment - 1L) == 0L) { "alignment must be a power of two" }
        // Skip every undersized hole rather than walking the address tree from zero.
        for ((available, starts) in freeBySize.tailMap(size, true)) {
            for (start in starts) {
                val aligned = alignUp(start, alignment)
                val padding = aligned - start
                if (aligned < start || padding > available - size) continue
                removeFreeRange(start, available)
                if (padding > 0L) addFreeRange(start, padding)
                val end = aligned + size
                val tail = start + available - end
                if (tail > 0L) addFreeRange(end, tail)
                allocatedBytes += size
                return Allocation(aligned, size).also(live::add)
            }
        }
        return null
    }

    fun free(allocation: Allocation) {
        check(live.remove(allocation)) { "allocation is not live" }
        allocatedBytes -= allocation.size
        var start = allocation.offset
        var size = allocation.size
        val lower = free.floorEntry(start)
        if (lower != null && lower.key + lower.value == start) {
            start = lower.key
            size += lower.value
            removeFreeRange(lower.key, lower.value)
        }
        val upper = free.ceilingEntry(start)
        if (upper != null && start + size == upper.key) {
            size += upper.value
            removeFreeRange(upper.key, upper.value)
        }
        addFreeRange(start, size)
    }

    private fun addFreeRange(start: Long, size: Long) {
        free[start] = size
        freeBySize.getOrPut(size) { TreeSet() }.add(start)
    }

    private fun removeFreeRange(start: Long, size: Long) {
        free.remove(start)
        val starts = freeBySize.getValue(size)
        starts.remove(start)
        if (starts.isEmpty()) freeBySize.remove(size)
    }

    fun liveBytes(): Long = allocatedBytes
    fun freeBytes(): Long = capacity - liveBytes()

    private fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) and -alignment
}

/** Lazily-grown device-buffer chunks with best-fit logical ranges. */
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
            BestFitSuballocator(capacity),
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
        private val allocation: BestFitSuballocator.Allocation,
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
        val allocator: BestFitSuballocator,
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

/** Full-accounting planner with linear bump cursor and token completion ring. Zero TreeMap heap allocations. */
internal class TransientArenaPlanner(private val capacity: Long) {
    data class Reservation(val kind: TransientClass, val offset: Long, val size: Long)
    data class Batch(val reservations: List<Reservation>, val bytes: Long)

    private class InFlightBatch(
        val token: GpuCompletionToken,
        val reservations: List<Reservation>,
        val bytes: Long,
    )

    private var bumpCursor = 0L
    private var pendingStartCursor = 0L
    private var liveBytes = 0L
    private val pending = ArrayList<Reservation>()
    private val inFlight = ArrayDeque<InFlightBatch>()

    fun reserve(kind: TransientClass, size: Long, alignment: Long = 1L): Reservation {
        require(size > 0L) { "size must be positive" }
        val alignedOffset = alignUp(bumpCursor, alignment)
        if (alignedOffset + size > capacity) {
            val wrappedAligned = 0L
            if (wrappedAligned + size > capacity || liveBytes + size > capacity) {
                error("transient arena exhausted: requested=$size live=$liveBytes capacity=$capacity")
            }
            if (inFlight.any { batch -> batch.reservations.any { it.offset < wrappedAligned + size } }) {
                error("transient arena exhausted: requested=$size live=$liveBytes capacity=$capacity")
            }
            bumpCursor = wrappedAligned + size
            liveBytes += size
            val reservation = Reservation(kind, wrappedAligned, size)
            pending += reservation
            return reservation
        }
        if (liveBytes + size > capacity) {
            error("transient arena exhausted: requested=$size live=$liveBytes capacity=$capacity")
        }
        if (bumpCursor < (inFlight.lastOrNull()?.reservations?.lastOrNull()?.let { it.offset + it.size } ?: 0L)) {
            val end = alignedOffset + size
            if (inFlight.any { batch -> batch.reservations.any { res -> res.offset < end && res.offset + res.size > alignedOffset } }) {
                error("transient arena exhausted: requested=$size live=$liveBytes capacity=$capacity")
            }
        }
        bumpCursor = alignedOffset + size
        liveBytes += size
        val reservation = Reservation(kind, alignedOffset, size)
        pending += reservation
        return reservation
    }

    fun seal(token: GpuCompletionToken): Batch {
        val reservations = ArrayList(pending)
        val bytes = reservations.sumOf(Reservation::size)
        pending.clear()
        pendingStartCursor = bumpCursor
        if (reservations.isNotEmpty()) {
            inFlight += InFlightBatch(token, reservations, bytes)
        }
        return Batch(reservations, bytes)
    }

    fun abort() {
        liveBytes -= pending.sumOf(Reservation::size)
        bumpCursor = pendingStartCursor
        pending.clear()
        if (inFlight.isEmpty() && pending.isEmpty()) {
            bumpCursor = 0L
            pendingStartCursor = 0L
            liveBytes = 0L
        }
    }

    fun reclaim(completed: GpuCompletionToken) {
        while (inFlight.firstOrNull()?.token?.let { it <= completed } == true) {
            val batch = inFlight.removeFirst()
            liveBytes -= batch.bytes
        }
        if (inFlight.isEmpty() && pending.isEmpty()) {
            bumpCursor = 0L
            pendingStartCursor = 0L
            liveBytes = 0L
        }
    }

    fun liveBytes(): Long = liveBytes

    private fun alignUp(value: Long, alignment: Long): Long =
        if (alignment <= 1L) value else ((value + alignment - 1L) / alignment) * alignment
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
        val completedEntries = pending.headMap(completedValue, true)
        val ready = completedEntries.values.toList()
        completedEntries.clear()
        for (callbacks in ready) {
            for (callback in callbacks) callback()
        }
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
internal class SceneSnapshot<R : SnapshotResource> private constructor(
    val sections: Map<Long, R>,
    private val groups: Map<Int, ResourceGroup<R>>,
) {
    constructor(sections: Map<Long, R>, copy: Boolean = true) : this(
        if (copy) {
            if (sections is Long2ObjectOpenHashMap<R>) sections.clone()
            else Long2ObjectOpenHashMap(sections)
        } else sections,
        buildResourceGroups(sections),
    )
    private var ownerLive = true
    private var references = 1
    private var lastUse: GpuCompletionToken? = null

    init {
        for (group in groups.values) group.retain()
    }

    /** Unchanged groups retain their resources once across successive scene versions. */
    @Synchronized
    fun successor(sections: Map<Long, R>, changedKeys: Set<Long>): SceneSnapshot<R> {
        check(ownerLive) { "snapshot owner was released" }
        val nextGroups = HashMap(groups)
        for ((index, keys) in changedKeys.groupBy(::groupIndex)) {
            val resources = it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap(
                groups[index]?.resources ?: emptyMap(),
            )
            for (key in keys) {
                val replacement = sections[key]
                if (replacement == null) resources.remove(key) else resources[key] = replacement
            }
            if (resources.isEmpty()) nextGroups.remove(index)
            else nextGroups[index] = ResourceGroup(resources)
        }
        return SceneSnapshot(sections, nextGroups)
    }

    @Synchronized
    fun markUsed(token: GpuCompletionToken) {
        check(references > 0) { "snapshot is released" }
        if (lastUse?.let { it < token } != false) lastUse = token
    }

    @Synchronized
    fun pin(): Pin<R> {
        check(ownerLive) { "snapshot owner was released" }
        references++
        return Pin(this)
    }

    @Synchronized
    fun release(freeList: TokenFreeList) {
        check(ownerLive) { "snapshot owner was already released" }
        ownerLive = false
        releaseReference(freeList)
    }

    @Synchronized
    private fun releaseReference(freeList: TokenFreeList) {
        check(references > 0) { "snapshot is released" }
        if (--references != 0) return
        // Pins retain the immutable snapshot, not each terrain BLAS on every frame.
        // Publish the latest use before dropping its single resource reference.
        for (group in groups.values) group.release(freeList, lastUse)
    }

    private class ResourceGroup<R : SnapshotResource>(val resources: Map<Long, R>) {
        private var references = 0
        private var lastUse: GpuCompletionToken? = null

        init { for (resource in resources.values) resource.retain() }

        @Synchronized
        fun retain() { references++ }

        @Synchronized
        fun release(freeList: TokenFreeList, token: GpuCompletionToken?) {
            if (token != null && lastUse?.let { it < token } != false) lastUse = token
            check(references > 0) { "resource group is released" }
            if (--references != 0) return
            for (resource in resources.values) {
                lastUse?.let(resource::markUsed)
                resource.release(freeList)
            }
        }
    }

    companion object {
        private fun groupIndex(key: Long): Int = it.unimi.dsi.fastutil.HashCommon.mix(key).toInt() and 255

        private fun <R : SnapshotResource> buildResourceGroups(sections: Map<Long, R>): Map<Int, ResourceGroup<R>> {
            if (sections.isEmpty()) return emptyMap()
            val groupBuilders = Int2ObjectOpenHashMap<Long2ObjectOpenHashMap<R>>()
            if (sections is Long2ObjectOpenHashMap<R>) {
                val iter = sections.long2ObjectEntrySet().fastIterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    val key = entry.longKey
                    val group = groupIndex(key)
                    var bucket = groupBuilders.get(group)
                    if (bucket == null) {
                        bucket = Long2ObjectOpenHashMap<R>()
                        groupBuilders.put(group, bucket)
                    }
                    bucket.put(key, entry.value)
                }
            } else {
                for ((key, value) in sections) {
                    val group = groupIndex(key)
                    var bucket = groupBuilders.get(group)
                    if (bucket == null) {
                        bucket = Long2ObjectOpenHashMap<R>()
                        groupBuilders.put(group, bucket)
                    }
                    bucket.put(key, value)
                }
            }
            val result = Int2ObjectOpenHashMap<ResourceGroup<R>>(groupBuilders.size)
            val groupIter = groupBuilders.int2ObjectEntrySet().fastIterator()
            while (groupIter.hasNext()) {
                val entry = groupIter.next()
                result.put(entry.intKey, ResourceGroup(entry.value))
            }
            return result
        }
    }

    class Pin<R : SnapshotResource> internal constructor(private val snapshot: SceneSnapshot<R>) {
        internal val sections: Map<Long, R> get() = snapshot.sections
        private var live = true

        @Synchronized
        fun markSubmitted(token: GpuCompletionToken) {
            check(live) { "snapshot pin is closed" }
            snapshot.markUsed(token)
        }

        @Synchronized
        fun close(freeList: TokenFreeList) {
            if (!live) return
            live = false
            snapshot.releaseReference(freeList)
        }
    }
}

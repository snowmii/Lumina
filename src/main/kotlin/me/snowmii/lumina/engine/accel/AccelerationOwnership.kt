package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.BufferRange
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.GpuMemoryExhaustedException
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.vulkan.VkDevice
import java.util.*

internal class BestFitSuballocator(val capacity: Long) {
    @ConsistentCopyVisibility
    data class Allocation internal constructor(val offset: Long, val size: Long)

    private val free = TreeMap<Long, Long>()
    private val freeBySize = TreeMap<Long, TreeSet<Long>>()
    private val live = Collections.newSetFromMap(IdentityHashMap<Allocation, Boolean>())
    private var allocatedBytes = 0L

    init {
        require(capacity > 0L) { "capacity must be positive" }
        addFreeRange(0L, capacity)
    }

    fun allocate(size: Long, alignment: Long = 1L): Allocation? {
        require(size > 0L) { "size must be positive" }
        require(alignment > 0L && alignment and (alignment - 1L) == 0L) { "alignment must be a power of two" }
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

/**
 * Size of the next arena chunk: the doubling step (everything already reserved), capped at half of [headroom] so
 * growth approaches the device-local budget by the same factor of two and never claims all of it at once.
 * Null when [needed] alone exceeds [headroom]; VK_EXT_memory_budget allows allocations past the budget to fail.
 */
internal fun arenaChunkBytes(needed: Long, reserved: Long, headroom: Long): Long? =
    if (needed > headroom) null else maxOf(needed, minOf(reserved, headroom / 2))

/** Long-lived suballocations; new chunks double the reservation within the device-local budget [headroom]. */
internal class GpuBufferArena(
    private val device: VkDevice,
    private val headroom: () -> Long,
    private val create: (Long) -> DeviceBuffer,
) : AutoCloseable {
    private val chunks = ArrayList<Chunk>()
    private val liveByPurpose = HashMap<String, Long>()

    fun allocate(size: Long, alignment: Long = 1L, purpose: String = "other"): Slice {
        require(size > 0L) { "size must be positive" }
        for (chunk in chunks) {
            chunk.allocator.allocate(size, alignment)?.let { return Slice(chunk, it, purpose) }
        }
        val needed = VulkanMemory.alignUp(size, alignment)
        val capacity = arenaChunkBytes(needed, reservedBytes(), headroom())
            ?: throw GpuMemoryExhaustedException("terrain arena needs $needed bytes beyond the device-local budget")
        val chunk = Chunk(
            create(capacity),
            BestFitSuballocator(capacity),
        )
        chunks += chunk
        return Slice(chunk, requireNotNull(chunk.allocator.allocate(size, alignment)), purpose)
    }

    fun liveBytesByPurpose(): Map<String, Long> = HashMap(liveByPurpose)

    fun liveBytes(): Long = chunks.sumOf { it.allocator.liveBytes() }
    fun reservedBytes(): Long = chunks.sumOf { it.buffer.size() }

    fun trimEmptyChunks() {
        val iterator = chunks.iterator()
        while (iterator.hasNext()) {
            val chunk = iterator.next()
            if (chunk.allocator.liveBytes() == 0L) {
                chunk.buffer.destroy(device)
                iterator.remove()
            }
        }
    }

    override fun close() {
        check(liveBytes() == 0L) { "GPU arena still has ${liveBytes()} live bytes" }
        chunks.forEach { it.buffer.destroy(device) }
        chunks.clear()
    }

    internal inner class Slice internal constructor(
        private val chunk: Chunk,
        private val allocation: BestFitSuballocator.Allocation,
        private val purpose: String,
    ) : AutoCloseable {
        private var live = true

        init {
            liveByPurpose.merge(purpose, allocation.size, Long::plus)
        }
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
            liveByPurpose.merge(purpose, -allocation.size, Long::plus)
            chunk.allocator.free(allocation)
        }
    }

    internal class Chunk(
        val buffer: DeviceBuffer,
        val allocator: BestFitSuballocator,
    )
}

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

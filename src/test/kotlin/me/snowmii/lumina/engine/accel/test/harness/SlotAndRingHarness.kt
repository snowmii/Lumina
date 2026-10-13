package me.snowmii.lumina.engine.accel.test.harness

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap

/**
 * Requirement contracts and pure Kotlin reference implementations for
 * Feature 1 (Persistent Logical Slot Allocator), Feature 2 (Paged Geometry Table Indexing),
 * Feature 3 (Dynamic Capacity Growth), Feature 4 (Versioned FIF Storage Ring),
 * Feature 5 (Dirty-Slot Replay Engine), and Feature 6 (Deferred Memory Reclamation).
 */

enum class SlotMutation {
    ADD,
    UPDATE,
    REMOVE
}

interface LogicalSlotAllocatorContract {
    val capacity: Int
    val activeCount: Int
    fun allocate(): Int
    fun free(slot: Int)
    fun isAllocated(slot: Int): Boolean
    fun grow(newCapacity: Int)
    val occupancyRate: Double get() = if (capacity == 0) 0.0 else activeCount.toDouble() / capacity
    val shouldGrow: Boolean get() = occupancyRate >= 0.90
    fun nextGrownCapacity(): Int = (capacity * 1.5).toInt()
}

class BitSetLogicalSlotAllocator(
    initialCapacity: Int = 8192
) : LogicalSlotAllocatorContract {
    override var capacity: Int = initialCapacity
        private set
    override var activeCount: Int = 0
        private set

    private var words: LongArray = LongArray((initialCapacity + 63) ushr 6)

    override fun allocate(): Int {
        for (i in words.indices) {
            val word = words[i]
            if (word != -1L) { // not all 64 bits set
                val freeBit = java.lang.Long.numberOfTrailingZeros(word.inv())
                val slot = (i shl 6) or freeBit
                if (slot < capacity) {
                    words[i] = word or (1L shl freeBit)
                    activeCount++
                    return slot
                }
            }
        }
        return -1 // Full
    }

    override fun free(slot: Int) {
        require(slot in 0 until capacity) { "Slot $slot out of bounds [0, $capacity)" }
        val wordIdx = slot ushr 6
        val bit = 1L shl (slot and 63)
        if ((words[wordIdx] and bit) != 0L) {
            words[wordIdx] = words[wordIdx] and bit.inv()
            activeCount--
        }
    }

    override fun isAllocated(slot: Int): Boolean {
        if (slot !in 0 until capacity) return false
        val wordIdx = slot ushr 6
        val bit = 1L shl (slot and 63)
        return (words[wordIdx] and bit) != 0L
    }

    override fun grow(newCapacity: Int) {
        require(newCapacity > capacity) { "New capacity $newCapacity must be > current $capacity" }
        val newWordCount = (newCapacity + 63) ushr 6
        val newWords = LongArray(newWordCount)
        System.arraycopy(words, 0, newWords, 0, words.size)
        words = newWords
        capacity = newCapacity
    }
}

data class SlotRecord(
    val slot: Int,
    var sectionKey: Long,
    var blasAddress: Long,
    var geometryBase: Int
)

class PagedGeometryTable(
    var capacity: Int = 8192
) {
    companion object {
        const val RECORDS_PER_SLOT = 2
        const val RECORD_BYTES = 88
        const val BYTES_PER_SLOT = RECORDS_PER_SLOT * RECORD_BYTES // 176 bytes
    }

    var data: ByteArray = ByteArray(capacity * BYTES_PER_SLOT)
        private set

    fun getByteOffset(slot: Int): Int = slot * BYTES_PER_SLOT

    fun writeRecord(slot: Int, geometryIndex: Int, record: ByteArray) {
        require(slot in 0 until capacity) { "Slot $slot out of bounds" }
        require(geometryIndex in 0 until RECORDS_PER_SLOT) { "GeometryIndex must be 0 or 1" }
        require(record.size == RECORD_BYTES) { "Record size must be $RECORD_BYTES bytes" }
        val offset = getByteOffset(slot) + (geometryIndex * RECORD_BYTES)
        System.arraycopy(record, 0, data, offset, RECORD_BYTES)
    }

    fun readRecord(instanceCustomIndex: Int, geometryIndex: Int): ByteArray {
        val recordIndex = instanceCustomIndex + geometryIndex
        val offset = recordIndex * RECORD_BYTES
        require(offset + RECORD_BYTES <= data.size) { "Record offset out of table bounds" }
        val out = ByteArray(RECORD_BYTES)
        System.arraycopy(data, offset, out, 0, RECORD_BYTES)
        return out
    }

    fun resize(newCapacity: Int) {
        val newData = ByteArray(newCapacity * BYTES_PER_SLOT)
        System.arraycopy(data, 0, newData, 0, minOf(data.size, newData.size))
        data = newData
        capacity = newCapacity
    }
}

class LogicalSceneRegistry(
    val allocator: LogicalSlotAllocatorContract = BitSetLogicalSlotAllocator()
) {
    private val keyToSlot = Long2IntOpenHashMap().apply { defaultReturnValue(-1) }
    private val slotToRecord = HashMap<Int, SlotRecord>()
    var globalMutationRevision: Long = 0L
        private set

    // Circular mutation log: records (revision, slot)
    val mutationLog = ArrayList<Pair<Long, Int>>()
    val LOG_CAPACITY = 16384

    fun getSlot(sectionKey: Long): Int = keyToSlot.get(sectionKey)

    fun getRecord(slot: Int): SlotRecord? = slotToRecord[slot]

    fun register(sectionKey: Long, blasAddress: Long, geometryBase: Int): Int {
        val existing = keyToSlot.get(sectionKey)
        if (existing != -1) {
            val record = slotToRecord[existing]!!
            record.blasAddress = blasAddress
            record.geometryBase = geometryBase
            markDirty(existing, SlotMutation.UPDATE)
            return existing
        }

        if (allocator.shouldGrow) {
            allocator.grow(allocator.nextGrownCapacity())
        }

        var slot = allocator.allocate()
        if (slot == -1) {
            allocator.grow(allocator.nextGrownCapacity())
            slot = allocator.allocate()
        }
        if (slot == -1) {
            throw IllegalStateException("LogicalSlotAllocator full, capacity=${allocator.capacity}")
        }
        if (allocator.shouldGrow) {
            allocator.grow(allocator.nextGrownCapacity())
        }

        keyToSlot.put(sectionKey, slot)
        val rec = SlotRecord(slot, sectionKey, blasAddress, geometryBase)
        slotToRecord[slot] = rec
        markDirty(slot, SlotMutation.ADD)
        if (allocator.shouldGrow) {
            allocator.grow(allocator.nextGrownCapacity())
        }
        return slot
    }

    fun unregister(sectionKey: Long): Int {
        val slot = keyToSlot.remove(sectionKey)
        if (slot == -1) return -1
        slotToRecord.remove(slot)
        allocator.free(slot)
        markDirty(slot, SlotMutation.REMOVE)
        return slot
    }

    fun markDirty(slot: Int, mutationType: SlotMutation) {
        globalMutationRevision++
        mutationLog.add(Pair(globalMutationRevision, slot))
        if (mutationLog.size > LOG_CAPACITY * 2) {
            val trim = mutationLog.subList(mutationLog.size - LOG_CAPACITY, mutationLog.size)
            val trimmedList = ArrayList(trim)
            mutationLog.clear()
            mutationLog.addAll(trimmedList)
        }
    }

    fun drainDirtySlots(lastRevision: Long, outSlots: MutableList<Int>): Long {
        val delta = globalMutationRevision - lastRevision
        if (delta <= 0L) {
            return globalMutationRevision
        }

        if (delta > LOG_CAPACITY) {
            // Full resync fallback
            for (slot in 0 until allocator.capacity) {
                if (allocator.isAllocated(slot)) {
                    outSlots.add(slot)
                }
            }
            return globalMutationRevision
        }

        // Replay mutations in (lastRevision, globalMutationRevision]
        val seen = HashSet<Int>()
        for (i in mutationLog.indices) {
            val entry = mutationLog[i]
            if (entry.first > lastRevision && entry.first <= globalMutationRevision) {
                if (seen.add(entry.second)) {
                    outSlots.add(entry.second)
                }
            }
        }
        return globalMutationRevision
    }
}

class VersionedFrameRing(
    val ringSize: Int = 3,
    var capacity: Int = 8192
) {
    // 64 bytes per instance: 16 floats
    val instanceBuffers: Array<FloatArray> = Array(ringSize) { FloatArray(capacity * 16) }
    val geometryTables: Array<PagedGeometryTable> = Array(ringSize) { PagedGeometryTable(capacity) }
    val lastSyncedRevisions: LongArray = LongArray(ringSize) { 0L }

    fun syncFrame(frameIndex: Int, registry: LogicalSceneRegistry, outUpdatedSlots: MutableList<Int> = mutableListOf()): Int {
        val lastRev = lastSyncedRevisions[frameIndex]
        val dirtySlots = mutableListOf<Int>()
        val newRev = registry.drainDirtySlots(lastRev, dirtySlots)

        val instances = instanceBuffers[frameIndex]
        val geomTable = geometryTables[frameIndex]

        for (slot in dirtySlots) {
            val rec = registry.getRecord(slot)
            val baseIdx = slot * 16
            if (rec != null) {
                // Bytes 48..51: customIndex (slot * 2) & mask (0xFF)
                instances[baseIdx + 12] = Float.fromBits((slot * 2) or (0xFF shl 24))
                // Bytes 56..63: accelerationStructureReference (blasAddress)
                val lowAddr = (rec.blasAddress and 0xFFFFFFFFL).toInt()
                val highAddr = (rec.blasAddress ushr 32).toInt()
                instances[baseIdx + 14] = Float.fromBits(lowAddr)
                instances[baseIdx + 15] = Float.fromBits(highAddr)
            } else {
                // Zero out unallocated slot
                for (offset in 0 until 16) {
                    instances[baseIdx + offset] = 0.0f
                }
            }
            outUpdatedSlots.add(slot)
        }

        lastSyncedRevisions[frameIndex] = newRev
        return dirtySlots.size
    }

    fun resize(newCapacity: Int) {
        for (i in 0 until ringSize) {
            val newInstances = FloatArray(newCapacity * 16)
            System.arraycopy(instanceBuffers[i], 0, newInstances, 0, minOf(instanceBuffers[i].size, newInstances.size))
            instanceBuffers[i] = newInstances
            geometryTables[i].resize(newCapacity)
        }
        capacity = newCapacity
    }
}

class GpuCompletionToken(
    val tokenId: Long,
    @Volatile var isCompleted: Boolean = false
)

class DeferredBlasReclaimer {
    data class RetiredBlas(
        val blasAddress: Long,
        val token: GpuCompletionToken,
        val slot: Int
    )

    private val retiredQueue = mutableListOf<RetiredBlas>()

    fun defer(blasAddress: Long, token: GpuCompletionToken, slot: Int) {
        retiredQueue.add(RetiredBlas(blasAddress, token, slot))
    }

    fun pollReclamations(): List<RetiredBlas> {
        val ready = mutableListOf<RetiredBlas>()
        val it = retiredQueue.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.token.isCompleted) {
                ready.add(item)
                it.remove()
            }
        }
        return ready
    }

    val pendingCount: Int get() = retiredQueue.size
}

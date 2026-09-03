package me.snowmii.lumina.engine

import me.snowmii.vklib.api.GpuCompletionToken
import me.snowmii.vklib.api.VulkanAlignments
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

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

internal enum class TransientClass { STAGING, EXPANDED_VERTICES, METADATA, AS_STORAGE, INSTANCES, SCRATCH }

/** Fixed ring admission. Busy slots defer work; callers never wait for GPU progress. */
internal class CompletionRing(private val size: Int) {
    private val lastUse = arrayOfNulls<GpuCompletionToken>(size)
    private var cursor = -1
    var deferrals: Long = 0; private set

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

internal const val SECTION_BLOCK_SIZE = 16
internal const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
internal const val CANONICAL_MESH_CHUNK_BYTES = 4L * 1024L * 1024L
internal const val PLACEMENT_INFO_BYTES = 16L

internal fun budgetAligned(size: Long, alignment: Long): Long =
    (size + alignment - 1L) and -alignment

internal fun computeSectionDebugBounds(sectionX: Int, sectionY: Int, sectionZ: Int, triangleCount: Int): AccelDebugBlas {
    val minX = sectionX * SECTION_BLOCK_SIZE
    val minY = sectionY * SECTION_BLOCK_SIZE
    val minZ = sectionZ * SECTION_BLOCK_SIZE
    return AccelDebugBlas(
        minBlockX = minX,
        minBlockY = minY,
        minBlockZ = minZ,
        maxBlockX = minX + SECTION_BLOCK_SIZE,
        maxBlockY = minY + SECTION_BLOCK_SIZE,
        maxBlockZ = minZ + SECTION_BLOCK_SIZE,
        cluster = false,
        triangleCount = triangleCount,
    )
}

internal data class BlasSizing(val scratchBytes: Long, val storageBytes: Long) {
    companion object {
        val EMPTY = BlasSizing(0L, 0L)
    }
}

internal fun computeBuildCost(
    alignments: VulkanAlignments?,
    prepared: PreparedBlas,
    geometry: SectionGeometry,
    fallbackAttrsFloats: Int,
    lightCellsBytes: Int,
    sizing: BlasSizing,
    newCanonicalBytes: Long = 0L,
): AccelerationBuildCost {
    val addressAlignment = alignments?.bufferDeviceAddress() ?: 64L
    val storageAlignment = alignments?.accelerationStructureStorage() ?: 256L
    val scratchAlignment = alignments?.scratch() ?: 128L

    val expandedVertices = budgetAligned(prepared.vertices.size.toLong() * Float.SIZE_BYTES, addressAlignment)
    val canonicalAllocation = if (newCanonicalBytes == 0L) 0L else
        budgetAligned(maxOf(CANONICAL_MESH_CHUNK_BYTES, newCanonicalBytes), addressAlignment)
    val metadata = canonicalAllocation + listOf(
        geometry.shading.size.toLong() * Float.SIZE_BYTES,
        fallbackAttrsFloats.toLong() * Float.SIZE_BYTES,
        prepared.primitiveRefs.size.toLong() * Int.SIZE_BYTES,
        geometry.placements.size.toLong() * PLACEMENT_INFO_BYTES,
        lightCellsBytes.toLong(),
    ).sumOf { budgetAligned(it, addressAlignment) }
    return AccelerationBuildCost(
        triangles = prepared.triangleCount,
        stagingBytes = expandedVertices + metadata,
        expandedVertexBytes = expandedVertices,
        metadataBytes = metadata,
        accelerationStorageBytes = budgetAligned(sizing.storageBytes, storageAlignment),
        instanceBytes = 0L,
        scratchBytes = budgetAligned(sizing.scratchBytes, scratchAlignment),
    )
}

/**
 * Immutable build packet produced off-thread by workers.
 * Contains pre-flattened geometry, pre-queried sizing, and pre-computed build cost.
 */
internal data class SectionBuildPacket(
    val key: Long,
    val epoch: Long,
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    /** Expanded fallback payload for fluids and unsupported meshes. */
    val accel: SectionAccelArrays,
    val prepared: PreparedBlas,
    val sourceRevision: Long,
    val geometry: SectionGeometry = SectionGeometry(emptyArray(), FloatArray(0)),
    /** Vanilla BLOCK and SKY light for all 4096 section cells. */
    val lightCells: ByteArray = ByteArray(4096),
    val revision: Int,
    val sizing: BlasSizing = BlasSizing.EMPTY,
    val cost: AccelerationBuildCost = AccelerationBuildCost.EMPTY,
    val debugBounds: AccelDebugBlas = computeSectionDebugBounds(sectionX, sectionY, sectionZ, prepared.triangleCount),
)

internal typealias SectionAccelInput = SectionBuildPacket

internal data class FrameSchedule(
    val retires: List<Long>,
    val builds: List<SectionBuildPacket>,
    val plannedTransientBytes: Long,
)

/**
 * Stage 4 Build Scheduler.
 *
 * Two queues, fixed budgets, no adaptive machinery:
 * - build: reachable sections needing (re)build, sorted by distance
 * - retire: unloads and cache eviction, bounded per frame
 *
 * Workers produce immutable build packets (flattened + sized off thread);
 * render thread only records.
 * Coalescing: pending[key] = newest revision; superseded packets drop.
 */
internal class AccelerationBuildScheduler(
    val maxBuildsPerFrame: Int = 8,
    val maxTrianglesPerFrame: Int = 100_000,
    val maxRetiresPerFrame: Int = 32,
    val maxScratchBytes: Long = MAX_SCRATCH_BYTES,
) {
    private val pendingBuilds = ConcurrentHashMap<Long, SectionBuildPacket>()
    private val pendingRetires = ConcurrentLinkedQueue<Long>()
    private val queuedRetires = ConcurrentHashMap.newKeySet<Long>()

    fun offerBuild(packet: SectionBuildPacket): Boolean {
        var accepted = false
        pendingBuilds.compute(packet.key) { _, current ->
            if (current != null && supersedes(current.sourceRevision, current.revision, packet.sourceRevision, packet.revision)) {
                accepted = false
                current
            } else {
                accepted = true
                packet
            }
        }
        if (accepted) {
            queuedRetires.remove(packet.key)
        }
        return accepted
    }

    fun offerRetire(key: Long) {
        pendingBuilds.remove(key)
        if (queuedRetires.add(key)) {
            pendingRetires.offer(key)
        }
    }

    fun hasPendingBuilds(): Boolean = pendingBuilds.isNotEmpty()
    fun hasPendingRetires(): Boolean = queuedRetires.isNotEmpty()
    fun hasPendingWork(): Boolean = hasPendingBuilds() || hasPendingRetires()

    fun pendingBuildCount(): Int = pendingBuilds.size
    fun pendingRetireCount(): Int = queuedRetires.size

    fun getPendingBuild(key: Long): SectionBuildPacket? = pendingBuilds[key]

    fun clear() {
        pendingBuilds.clear()
        pendingRetires.clear()
        queuedRetires.clear()
    }

    fun schedule(
        cameraSectionX: Int,
        cameraSectionY: Int,
        cameraSectionZ: Int,
        sectionRadius: Int,
        reachableSections: Set<Long>?,
        currentResidentKeys: Set<Long>,
        isResidentUpToDate: (key: Long, revision: Int) -> Boolean,
        availableTransientBytes: Long,
        currentEpoch: Long,
    ): FrameSchedule {
        // 1. Check for newly out-of-bounds or unreachable resident sections to retire
        for (key in currentResidentKeys) {
            if (shouldCullSection(key, cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius, reachableSections)) {
                offerRetire(key)
            }
        }

        // 2. Bounded retire processing: pop up to maxRetiresPerFrame keys that are resident
        val retires = ArrayList<Long>(maxRetiresPerFrame)
        while (retires.size < maxRetiresPerFrame) {
            val candidate = pendingRetires.poll() ?: break
            queuedRetires.remove(candidate)
            if (candidate in currentResidentKeys) {
                retires += candidate
            }
        }

        // 3. Build candidate filtering
        val it = pendingBuilds.entries.iterator()
        val candidates = ArrayList<SectionBuildPacket>()
        while (it.hasNext()) {
            val entry = it.next()
            val packet = entry.value
            if (packet.epoch != currentEpoch) {
                it.remove()
                continue
            }
            if (shouldCullSection(packet.key, cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius, reachableSections)) {
                it.remove()
                if (packet.key in currentResidentKeys) {
                    offerRetire(packet.key)
                }
                continue
            }
            if (isResidentUpToDate(packet.key, packet.revision)) {
                it.remove()
                continue
            }
            candidates += packet
        }

        // 4. Sort build candidates: distance to camera section ascending, then tie-break by key
        candidates.sortWith(
            compareBy(
                {
                    val dx = it.sectionX - cameraSectionX
                    val dy = it.sectionY - cameraSectionY
                    val dz = it.sectionZ - cameraSectionZ
                    dx.toLong() * dx + dy.toLong() * dy + dz.toLong() * dz
                },
                { it.key },
            )
        )

        // 5. Fixed budget admission
        val planner = AccelerationBuildPlanner(
            maxBuilds = maxBuildsPerFrame,
            maxTriangles = maxTrianglesPerFrame,
            maxTransientBytes = availableTransientBytes,
        )
        val admitted = ArrayList<SectionBuildPacket>(maxBuildsPerFrame)
        for (packet in candidates) {
            if (admitted.size >= maxBuildsPerFrame) break
            if (packet.prepared.triangleCount == 0) {
                admitted += packet
                pendingBuilds.remove(packet.key)
                continue
            }
            if (packet.sizing.scratchBytes > maxScratchBytes) {
                pendingBuilds.remove(packet.key)
                continue
            }
            if (planner.admit(packet.cost)) {
                admitted += packet
                pendingBuilds.remove(packet.key)
            } else {
                // Fixed budget reached: preserve remaining in pendingBuilds
                break
            }
        }

        return FrameSchedule(retires, admitted, planner.transientBytes)
    }
}

internal data class AccelerationBuildCost(
    val triangles: Int,
    val stagingBytes: Long,
    val expandedVertexBytes: Long,
    val metadataBytes: Long,
    val accelerationStorageBytes: Long,
    val instanceBytes: Long,
    val scratchBytes: Long,
) {
    val transientBytes: Long
        get() = stagingBytes + expandedVertexBytes + metadataBytes + accelerationStorageBytes + instanceBytes + scratchBytes

    companion object {
        val EMPTY = AccelerationBuildCost(0, 0L, 0L, 0L, 0L, 0L, 0L)
    }
}

/** Fixed-budget admission in nearest-first caller order. */
internal class AccelerationBuildPlanner(
    private val maxBuilds: Int,
    private val maxTriangles: Int,
    private val maxTransientBytes: Long,
) {
    var builds: Int = 0; private set
    var triangles: Int = 0; private set
    var transientBytes: Long = 0L; private set

    fun reserveTransient(bytes: Long): Boolean {
        require(bytes >= 0L) { "bytes must not be negative" }
        if (transientBytes > maxTransientBytes - bytes) return false
        transientBytes += bytes
        return true
    }

    fun admit(cost: AccelerationBuildCost): Boolean {
        if (builds >= maxBuilds || triangles + cost.triangles > maxTriangles ||
            transientBytes > maxTransientBytes - cost.transientBytes
        ) return false
        builds++
        triangles += cost.triangles
        transientBytes += cost.transientBytes
        return true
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

    @Synchronized
    internal fun referenceCount(): Int = references
    protected abstract fun destroyResource()
}

/** Immutable section-key to resource value. Owner and pins hold independent CPU references. */
internal class SceneSnapshot<R : SnapshotResource>(sections: Map<Long, R>) {
    val sections: Map<Long, R> = sections.toMap()
    private var ownerLive = true

    init {
        this.sections.values.toSet().forEach(SnapshotResource::retain)
    }

    fun markUsed(token: GpuCompletionToken) = sections.values.toSet().forEach { it.markUsed(token) }

    fun pin(): Pin<R> {
        check(ownerLive) { "snapshot owner was released" }
        sections.values.toSet().forEach(SnapshotResource::retain)
        return Pin(sections)
    }

    fun release(freeList: TokenFreeList) {
        check(ownerLive) { "snapshot owner was already released" }
        ownerLive = false
        sections.values.toSet().forEach { it.release(freeList) }
    }

    class Pin<R : SnapshotResource> internal constructor(private val sections: Map<Long, R>) {
        private var live = true

        @Synchronized
        fun markSubmitted(token: GpuCompletionToken) {
            check(live) { "snapshot pin is closed" }
            sections.values.toSet().forEach { it.markUsed(token) }
        }

        @Synchronized
        fun close(freeList: TokenFreeList) {
            if (!live) return
            live = false
            sections.values.toSet().forEach { it.release(freeList) }
        }
    }
}


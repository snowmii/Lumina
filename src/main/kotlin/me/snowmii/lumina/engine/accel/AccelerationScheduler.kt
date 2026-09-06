package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.vklib.api.VulkanAlignments
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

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
 * Build Scheduler.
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
    val maxBuildsPerFrame: Int = 4,
    val maxTrianglesPerFrame: Int = 30_000,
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
    var builds: Int = 0
        private set
    var triangles: Int = 0
        private set
    var transientBytes: Long = 0L
        private set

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

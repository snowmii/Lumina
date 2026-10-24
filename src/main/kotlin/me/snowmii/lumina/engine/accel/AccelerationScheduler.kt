package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.Long2IntMap
import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.lumina.vk.VulkanAlignments
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.core.SectionPos
import net.minecraft.world.phys.AABB
import me.snowmii.lumina.engine.accel.streaming.WorkBudget
import me.snowmii.lumina.engine.accel.streaming.estimatedBuildWork

internal const val SECTION_BLOCK_SIZE = 16
internal const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
private const val VERTEX_FLOATS_PER_TRIANGLE = 9
private const val POSITION_COMPONENTS = 3

internal fun budgetAligned(size: Long, alignment: Long): Long =
    (size + alignment - 1L) and -alignment

internal fun computeSectionDebugBounds(
    sectionX: Int,
    sectionY: Int,
    sectionZ: Int,
    triangleCount: Int,
    triangleVertices: FloatArray = FloatArray(0),
): AccelDebugBlas {
    val minX = sectionX * SECTION_BLOCK_SIZE
    val minY = sectionY * SECTION_BLOCK_SIZE
    val minZ = sectionZ * SECTION_BLOCK_SIZE
    val completeTriangles = minOf(triangleCount, triangleVertices.size / VERTEX_FLOATS_PER_TRIANGLE)
    val vertexFloats = completeTriangles * VERTEX_FLOATS_PER_TRIANGLE
    val geometryBounds = if (vertexFloats > 0) {
        var localMinX = triangleVertices[0]
        var localMinY = triangleVertices[1]
        var localMinZ = triangleVertices[2]
        var localMaxX = localMinX
        var localMaxY = localMinY
        var localMaxZ = localMinZ
        for (offset in POSITION_COMPONENTS until vertexFloats step POSITION_COMPONENTS) {
            val x = triangleVertices[offset]
            val y = triangleVertices[offset + 1]
            val z = triangleVertices[offset + 2]
            localMinX = minOf(localMinX, x)
            localMinY = minOf(localMinY, y)
            localMinZ = minOf(localMinZ, z)
            localMaxX = maxOf(localMaxX, x)
            localMaxY = maxOf(localMaxY, y)
            localMaxZ = maxOf(localMaxZ, z)
        }
        AABB(
            minX + localMinX.toDouble(), minY + localMinY.toDouble(), minZ + localMinZ.toDouble(),
            minX + localMaxX.toDouble(), minY + localMaxY.toDouble(), minZ + localMaxZ.toDouble(),
        )
    } else {
        AABB(
            minX.toDouble(), minY.toDouble(), minZ.toDouble(),
            (minX + SECTION_BLOCK_SIZE).toDouble(),
            (minY + SECTION_BLOCK_SIZE).toDouble(),
            (minZ + SECTION_BLOCK_SIZE).toDouble(),
        )
    }
    return AccelDebugBlas(
        minBlockX = minX,
        minBlockY = minY,
        minBlockZ = minZ,
        maxBlockX = minX + SECTION_BLOCK_SIZE,
        maxBlockY = minY + SECTION_BLOCK_SIZE,
        maxBlockZ = minZ + SECTION_BLOCK_SIZE,
        triangleCount = triangleCount,
        triangleVertices = triangleVertices,
        geometryBounds = geometryBounds,
    )
}

internal data class BlasSizing(val scratchBytes: Long, val storageBytes: Long, val micromapStorageBytes: Long = 0L) {
    companion object {
        val EMPTY = BlasSizing(0L, 0L)
    }
}

internal fun computeBuildCost(
    alignments: VulkanAlignments?,
    prepared: PreparedBlas,
    fallbackRecordWords: Int,
    sizing: BlasSizing,
    opacity: OpacityMicromapData = OpacityMicromapData.EMPTY,
): AccelerationBuildCost {
    val addressAlignment = alignments?.bufferDeviceAddress() ?: 64L
    val storageAlignment = alignments?.accelerationStructureStorage() ?: 256L
    val scratchAlignment = alignments?.scratch() ?: 128L

    val expandedVertices = budgetAligned(prepared.vertices.size.toLong() * Float.SIZE_BYTES, addressAlignment)
    val metadata = budgetAligned(fallbackRecordWords.toLong() * Int.SIZE_BYTES, addressAlignment)
    return AccelerationBuildCost(
        triangles = prepared.triangleCount,
        stagingBytes = expandedVertices + metadata + opacity.uploadBytes,
        expandedVertexBytes = expandedVertices + opacity.uploadBytes,
        metadataBytes = metadata,
        accelerationStorageBytes = budgetAligned(sizing.storageBytes, storageAlignment) +
            budgetAligned(sizing.micromapStorageBytes, 256L),
        instanceBytes = 0L,
        scratchBytes = budgetAligned(sizing.scratchBytes, scratchAlignment),
        opacityMicrotriangles = opacity.triangles.size.toLong() * (1L shl (2 * OpacityMicromapData.LEVEL)),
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
    val geometry: SectionGeometry = SectionGeometry.EMPTY,
    val revision: Int,
    val sizing: BlasSizing = BlasSizing.EMPTY,
    val cost: AccelerationBuildCost = AccelerationBuildCost.EMPTY,
    val debugBounds: AccelDebugBlas = computeSectionDebugBounds(
        sectionX,
        sectionY,
        sectionZ,
        prepared.triangleCount,
        prepared.vertices,
    ),
    /** Per-geometry source ownership for a BLAS containing multiple sections. */
    val geometrySources: List<BlasGeometrySource> = emptyList(),
    val opacity: OpacityMicromapData = OpacityMicromapData.EMPTY,
    /** Frame-owned posed geometry bypasses terrain scheduling and uses fast builds. */
    val dynamic: Boolean = false,
    /** Optional width/height + RGBA8 image for non-block-atlas materials. */
    val textureWords: IntArray? = null,
    /** Verified model-local geometry; matching key/revision permits GPU BLAS reuse. */
    val dynamicRigid: Boolean = false,
    /** Row-major 3x4 model-to-section transform; section origin is added by the TLAS writer. */
    val dynamicTransform: FloatArray? = null,
    /** Nonzero groups must be admitted and published together, including empty removals. */
    val publicationBatch: Long = 0L,
    val publicationBatchSize: Int = 1,
    val particle: Boolean = false,
    /** The first-person body: light-visibility rays see it, path rays skip it. */
    val shadowOnly: Boolean = false,
) {
    val sourceSections: Set<Long> = if (geometrySources.isEmpty())
        setOf(SectionPos.asLong(sectionX, sectionY, sectionZ)) else geometrySources.mapTo(HashSet()) { it.sectionKey }

    fun geometryIsOpaque(index: Int): Boolean = geometrySources.getOrNull(index)?.opaque ?:
        (index == 0 && prepared.opaqueTriCount > 0)
}

internal data class BlasGeometrySource(val sectionKey: Long, val lightOffset: Int, val opaque: Boolean)

internal typealias SectionAccelInput = SectionBuildPacket

internal data class FrameSchedule(
    val retires: List<Long>,
    val builds: List<SectionBuildPacket>,
    val plannedTransientBytes: Long,
) {
    companion object { val EMPTY = FrameSchedule(emptyList(), emptyList(), 0L) }
}

/**
 * Build Scheduler.
 *
 * Incremental priority index with bounded intake, admission and visibility scans:
 * - build: reachable BLAS groups needing (re)build, prioritized by distance
 * - retire: unloads and cache eviction, bounded per frame
 *
 * Workers produce immutable build packets (flattened + sized off thread);
 * render thread only records.
 * Coalescing: pending[key] = newest revision; superseded packets drop.
 */
internal class AccelerationBuildScheduler(
    val maxBuildsPerFrame: Int = SceneAcceleration.MAX_BLAS_BUILDS_PER_FRAME,
    val maxTrianglesPerFrame: Int = SceneAcceleration.MAX_BLAS_TRIANGLES_PER_FRAME,
    val maxRetiresPerFrame: Int = 32,
    val maxScratchBytes: Long = MAX_SCRATCH_BYTES,
    val maxOpacityMicrotrianglesPerFrame: Long = SceneAcceleration.MAX_OPACITY_MICROTRIANGLES_PER_FRAME,
    val maxWorkUnitsPerFrame: Long = maxTrianglesPerFrame.toLong() + maxBuildsPerFrame * 200L,
    val maxStagingBytesPerFrame: Long = 16L * 1024L * 1024L,
    val maxCandidateChecksPerFrame: Int = 512,
) {
    private val workBudget = WorkBudget(maxWorkUnitsPerFrame)
    private val pendingBuilds = ConcurrentHashMap<Long, SectionBuildPacket>()
    private val changedPackets = LinkedHashMap<Long, SectionBuildPacket>()
    private val pendingSinceNanos = HashMap<Long, Long>()
    private val heldBuilds = HashSet<Long>()
    private val batches = HashMap<Long, MutableMap<Long, SectionBuildPacket>>()
    private val queuedRetires = LinkedHashSet<Long>()
    private val explicitRetires = HashSet<Long>()

    // Priorities are values, never callbacks into a changing resident map. Updating one
    // packet costs O(log N); commits do not invalidate and sort the entire backlog.
    private class Candidate(val packet: SectionBuildPacket, val resident: Boolean, val hop: Int, val distance: Long) {
        var deferred = false
    }
    private val candidates = java.util.TreeSet<Candidate> { a, b ->
        var order = b.resident.compareTo(a.resident)
        if (order == 0) order = a.hop.compareTo(b.hop)
        if (order == 0) order = a.distance.compareTo(b.distance)
        if (order == 0) order = a.packet.key.compareTo(b.packet.key)
        order
    }
    private val candidateByKey = HashMap<Long, Candidate>()
    private val leasedCandidates = ArrayList<Candidate>()
    private val deferredCandidates = ArrayDeque<Candidate>()
    private var lastAvailableTransientBytes = Long.MIN_VALUE
    private var refreshPackets: Iterator<SectionBuildPacket>? = null
    private var residentScan: Iterator<Long>? = null
    private var residentScanPending = false
    private var checkedResidents: Set<Long>? = null
    private var checkedResidentCount = -1
    private var checkedReachable: Set<Long>? = null
    private var checkedDistances: Long2IntMap? = null
    private var checkedCamera = Long.MIN_VALUE
    private var checkedRadius = -1
    private var checkedEpoch = Long.MIN_VALUE
    private var checkedTopologyReady = false

    var offeredBuilds: Long = 0L
        private set
    var completedBuilds: Long = 0L
        private set
    var completedBlases: Long = 0L
        private set
    var offeredTriangles: Long = 0L
        private set
    var completedTriangles: Long = 0L
        private set
    var lastCommittedTriangles: Int = 0
        private set
    var lastQueueLatencyNanos: Long = 0L
        private set
    var lastCandidateChecks: Int = 0
        private set
    val pendingBuildCount: Int get() = pendingBuilds.size
    val readyBuildCount: Int get() = candidates.size

    private fun removeCandidate(key: Long) {
        candidateByKey.remove(key)?.let { candidates.remove(it) }
    }

    private fun deferCandidate(candidate: Candidate) {
        leasedCandidates.removeAt(leasedCandidates.lastIndex)
        candidate.deferred = true
        deferredCandidates.addLast(candidate)
    }

    private fun removeBatchPacket(packet: SectionBuildPacket) {
        if (packet.publicationBatch == 0L) return
        val batch = batches[packet.publicationBatch] ?: return
        batch.remove(packet.key)
        if (batch.isEmpty()) batches.remove(packet.publicationBatch)
    }

    @Synchronized
    fun offerBuild(packet: SectionBuildPacket): Boolean {
        val current = pendingBuilds[packet.key]
        if (current != null && (current.epoch > packet.epoch ||
                current.epoch == packet.epoch && current.revision >= packet.revision)) return false
        current?.let(::removeBatchPacket)
        pendingBuilds[packet.key] = packet
        pendingSinceNanos[packet.key] = System.nanoTime()
        changedPackets[packet.key] = packet
        if (packet.publicationBatch != 0L) {
            batches.getOrPut(packet.publicationBatch) { HashMap() }[packet.key] = packet
        }
        queuedRetires.remove(packet.key)
        explicitRetires.remove(packet.key)
        offeredBuilds++
        offeredTriangles += packet.cost.triangles
        return true
    }

    @Synchronized
    fun offerRetire(key: Long) {
        heldBuilds.remove(key)
        pendingBuilds.remove(key)?.let(::removeBatchPacket)
        pendingSinceNanos.remove(key)
        changedPackets.remove(key)
        removeCandidate(key)
        explicitRetires.add(key)
        queuedRetires.add(key)
    }

    /** Selection is a lease: only a committed GPU result consumes the matching revision. */
    @Synchronized
    fun acknowledgeBuilds(built: Collection<SectionAccelBuild>) {
        lastCommittedTriangles = 0
        lastQueueLatencyNanos = 0L
        val now = System.nanoTime()
        for (result in built) {
            val packet = pendingBuilds[result.key] ?: continue
            if (packet.epoch != result.epoch || packet.revision != result.revision) continue
            workBudget.committed(estimatedBuildWork(packet.cost.triangles, packet.cost.stagingBytes))
            lastCommittedTriangles += packet.cost.triangles
            pendingSinceNanos.remove(result.key)?.let {
                lastQueueLatencyNanos = maxOf(lastQueueLatencyNanos, now - it)
            }
            completedBuilds++
            if (packet.prepared.triangleCount > 0) completedBlases++
            completedTriangles += packet.cost.triangles
            pendingBuilds.remove(result.key)
            changedPackets.remove(result.key)
            removeCandidate(result.key)
            removeBatchPacket(packet)
        }
    }

    @Synchronized
    fun acknowledgeRetires(keys: Collection<Long>) {
        for (key in keys) {
            queuedRetires.remove(key)
            explicitRetires.remove(key)
        }
    }

    fun hasPendingBuilds(): Boolean = pendingBuilds.isNotEmpty()
    @Synchronized fun hasPendingRetires(): Boolean = queuedRetires.isNotEmpty()
    @Synchronized fun hasPendingWork(): Boolean = hasPendingBuilds() || queuedRetires.isNotEmpty()
    fun getPendingBuild(key: Long): SectionBuildPacket? = pendingBuilds[key]

    @Synchronized
    fun pendingBatchKeys(key: Long): List<Long> {
        val batch = pendingBuilds[key]?.publicationBatch ?: return emptyList()
        return batches[batch]?.keys?.toList() ?: emptyList()
    }

    @Synchronized
    fun holdBuilds(keys: Collection<Long>) {
        for (key in keys) {
            heldBuilds.add(key)
            removeCandidate(key)
        }
    }

    @Synchronized
    fun releaseBuilds(keys: Collection<Long>) {
        for (key in keys) {
            heldBuilds.remove(key)
            pendingBuilds[key]?.let { changedPackets[key] = it }
        }
    }

    @Synchronized
    fun clear() {
        pendingBuilds.clear()
        changedPackets.clear()
        pendingSinceNanos.clear()
        heldBuilds.clear()
        batches.clear()
        candidates.clear()
        deferredCandidates.clear()
        candidateByKey.clear()
        queuedRetires.clear()
        explicitRetires.clear()
        refreshPackets = null
        residentScan = null
        residentScanPending = false
        checkedResidents = null
        checkedCamera = Long.MIN_VALUE
        checkedEpoch = Long.MIN_VALUE
        offeredBuilds = 0L
        completedBuilds = 0L
        completedBlases = 0L
        offeredTriangles = 0L
        completedTriangles = 0L
        lastQueueLatencyNanos = 0L
        workBudget.clear()
    }

    @Synchronized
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
        airDistances: Long2IntMap? = null,
        topologyReady: Boolean = true,
        frameDeficitNanos: Long = 0L,
        triangleAllowance: Int = maxTrianglesPerFrame,
    ): FrameSchedule {
        val camera = SectionPos.asLong(cameraSectionX, cameraSectionY, cameraSectionZ)
        val contextChanged = camera != checkedCamera || sectionRadius != checkedRadius ||
            reachableSections !== checkedReachable || airDistances !== checkedDistances ||
            topologyReady != checkedTopologyReady || currentEpoch != checkedEpoch
        val residentsChanged = currentResidentKeys !== checkedResidents || currentResidentKeys.size != checkedResidentCount
        if (contextChanged) {
            // Keep the existing index during incremental reprioritization. Admission
            // revalidates visibility; clearing it would starve the tail during flight.
            refreshPackets = pendingBuilds.values.iterator()
        } else if (residentsChanged && refreshPackets == null && pendingBuilds.isNotEmpty()) {
            refreshPackets = pendingBuilds.values.iterator()
        }
        if (contextChanged || residentsChanged) residentScanPending = true
        if (residentScan == null && residentScanPending) {
            // Revalidate each key against the current camera. Restarting on movement
            // would repeatedly visit the same prefix and never retire the distant tail.
            residentScan = currentResidentKeys.iterator()
            residentScanPending = false
        }
        checkedCamera = camera
        checkedRadius = sectionRadius
        checkedReachable = reachableSections
        checkedDistances = airDistances
        checkedTopologyReady = topologyReady
        checkedEpoch = currentEpoch
        checkedResidents = currentResidentKeys
        checkedResidentCount = currentResidentKeys.size
        lastCandidateChecks = 0

        if (contextChanged || availableTransientBytes != lastAvailableTransientBytes ||
            candidates.isEmpty() && changedPackets.isEmpty() && refreshPackets == null) {
            // Rotate rejected work rather than testing the same blocked prefix forever.
            // Limit retries so newly published small builds still get admission checks.
            var retries = 0
            while (deferredCandidates.isNotEmpty() && retries++ < maxOf(1, maxCandidateChecksPerFrame / 4)) {
                val candidate = deferredCandidates.removeFirst()
                if (candidateByKey[candidate.packet.key] !== candidate || !candidate.deferred) continue
                candidate.deferred = false
                candidates.add(candidate)
            }
        }
        lastAvailableTransientBytes = availableTransientBytes

        val scan = residentScan
        if (scan != null) {
            var checks = 0
            while (scan.hasNext() && checks++ < maxCandidateChecksPerFrame) {
                val key = scan.next()
                if (key !in currentResidentKeys) continue
                if (shouldCullSection(key, cameraSectionX, cameraSectionZ, sectionRadius,
                        if (topologyReady) reachableSections else null)) {
                    queuedRetires.add(key)
                } else if (topologyReady && key !in explicitRetires) queuedRetires.remove(key)
            }
            if (!scan.hasNext()) residentScan = null
        }

        if (!hasPendingWork() && refreshPackets == null && residentScan == null) {
            workBudget.beginFrame(frameDeficitNanos)
            return FrameSchedule.EMPTY
        }

        fun refresh(packet: SectionBuildPacket) {
            if (pendingBuilds[packet.key] !== packet) return
            if (packet.epoch != currentEpoch || isResidentUpToDate(packet.key, packet.revision)) {
                pendingBuilds.remove(packet.key)
                pendingSinceNanos.remove(packet.key)
                removeBatchPacket(packet)
                removeCandidate(packet.key)
                return
            }
            val resident = packet.key in currentResidentKeys
            val culled = shouldCullSection(packet.key,
                cameraSectionX, cameraSectionZ, sectionRadius, if (topologyReady) reachableSections else null)
            if (packet.key in heldBuilds || culled) {
                removeCandidate(packet.key)
                return
            }
            val hop = if (resident || !topologyReady) 0 else airDistances?.get(packet.key) ?: 0
            val dx = (packet.sectionX - cameraSectionX).toLong()
            val dy = (packet.sectionY - cameraSectionY).toLong()
            val dz = (packet.sectionZ - cameraSectionZ).toLong()
            val distance = dx * dx + dy * dy + dz * dz
            val previous = candidateByKey[packet.key]
            if (previous?.packet === packet && previous.resident == resident &&
                previous.hop == hop && previous.distance == distance) return
            removeCandidate(packet.key)
            Candidate(packet, resident, hop, distance).also {
                candidateByKey[packet.key] = it
                candidates.add(it)
            }
        }

        // Coalesce worker publications by section, and reserve half the intake for
        // reprioritization so a continuous stream cannot starve old pending packets.
        val changes = changedPackets.entries.iterator()
        var intake = 0
        while (changes.hasNext() && intake++ < maxCandidateChecksPerFrame / 2) {
            val packet = changes.next().value
            changes.remove()
            refresh(packet)
        }
        val packets = refreshPackets
        if (packets != null) {
            var checks = 0
            while (packets.hasNext() && checks++ < maxCandidateChecksPerFrame / 2) refresh(packets.next())
            if (!packets.hasNext()) refreshPackets = null
        }

        val retires = ArrayList<Long>(maxRetiresPerFrame)
        val retireIterator = queuedRetires.iterator()
        var retireChecks = 0
        while (retireIterator.hasNext() && retireChecks++ < maxCandidateChecksPerFrame && retires.size < maxRetiresPerFrame) {
            val key = retireIterator.next()
            if (key !in currentResidentKeys) {
                retireIterator.remove()
                explicitRetires.remove(key)
            } else {
                if (key in explicitRetires || shouldCullSection(key, cameraSectionX, cameraSectionZ, sectionRadius,
                        if (topologyReady) reachableSections else null)) {
                    retires.add(key)
                } else if (topologyReady) retireIterator.remove()
            }
        }

        val workAllowance = workBudget.beginFrame(frameDeficitNanos)
        val planner = AccelerationBuildPlanner(maxBuildsPerFrame, triangleAllowance,
            availableTransientBytes, maxOpacityMicrotrianglesPerFrame)
        val admitted = ArrayList<SectionBuildPacket>(maxBuildsPerFrame)
        var admittedWork = 0L
        var stagingBytes = 0L
        val visitedBatches = HashSet<Long>()
        leasedCandidates.clear()
        while (candidates.isNotEmpty() && lastCandidateChecks < maxCandidateChecksPerFrame && admitted.size < maxBuildsPerFrame) {
            val candidate = candidates.pollFirst() ?: break
            lastCandidateChecks++
            val packet = candidate.packet
            if (pendingBuilds[packet.key] !== packet || packet.key in heldBuilds || packet.epoch != currentEpoch) {
                candidateByKey.remove(packet.key, candidate)
                if (packet.epoch != currentEpoch && pendingBuilds.remove(packet.key, packet)) {
                    pendingSinceNanos.remove(packet.key)
                    removeBatchPacket(packet)
                }
                continue
            }
            leasedCandidates.add(candidate)
            val resident = packet.key in currentResidentKeys
            if (!(resident && !topologyReady) && shouldCullSection(packet.key, cameraSectionX,
                    cameraSectionZ, sectionRadius, if (topologyReady) reachableSections else null)) {
                deferCandidate(candidate)
                continue
            }
            val group = if (packet.publicationBatch == 0L) null else {
                if (!visitedBatches.add(packet.publicationBatch)) continue
                val members = batches[packet.publicationBatch]
                if (members == null || members.size != packet.publicationBatchSize) {
                    deferCandidate(candidate)
                    continue
                }
                members.values
            }
            var cost = AccelerationBuildCost.EMPTY
            var buildCount = 0
            var blocked = false
            fun add(member: SectionBuildPacket) {
                if (member.epoch != currentEpoch || member.key in heldBuilds || member.sizing.scratchBytes > maxScratchBytes ||
                    shouldCullSection(member.key, cameraSectionX, cameraSectionZ, sectionRadius,
                        if (topologyReady) reachableSections else null) && !(member.key in currentResidentKeys && !topologyReady)) {
                    blocked = true
                }
                if (member.prepared.triangleCount > 0) {
                    buildCount++
                    val c = member.cost
                    cost = if (buildCount == 1) c else AccelerationBuildCost(cost.triangles + c.triangles,
                        cost.stagingBytes + c.stagingBytes, cost.expandedVertexBytes + c.expandedVertexBytes,
                        cost.metadataBytes + c.metadataBytes, cost.accelerationStorageBytes + c.accelerationStorageBytes,
                        cost.instanceBytes + c.instanceBytes, cost.scratchBytes + c.scratchBytes,
                        cost.opacityMicrotriangles + c.opacityMicrotriangles)
                }
            }
            if (group == null) add(packet) else for (member in group) add(member)
            if (blocked) {
                deferCandidate(candidate)
                continue
            }
            val work = estimatedBuildWork(cost.triangles, cost.stagingBytes) + maxOf(0, buildCount - 1) * 200L
            val groupSize = group?.size ?: 1
            if (cost.stagingBytes > maxStagingBytesPerFrame - stagingBytes ||
                admitted.isNotEmpty() && (admittedWork + work > workAllowance || admitted.size + groupSize > maxBuildsPerFrame)) {
                deferCandidate(candidate)
                continue
            }
            if (!planner.admit(cost, buildCount)) {
                deferCandidate(candidate)
                continue
            }
            if (group == null) admitted.add(packet) else admitted.addAll(group)
            admittedWork += work
            stagingBytes += cost.stagingBytes
            // Once a target is exhausted there is no reason to revisit the backlog.
            if (admittedWork >= workAllowance || planner.triangles >= triangleAllowance ||
                planner.transientBytes >= availableTransientBytes || stagingBytes >= maxStagingBytesPerFrame) break
        }
        candidates.addAll(leasedCandidates)
        leasedCandidates.clear()
        return if (admitted.isEmpty() && retires.isEmpty()) FrameSchedule.EMPTY else FrameSchedule(retires, admitted, planner.transientBytes)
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
    val opacityMicrotriangles: Long = 0L,
) {
    val transientBytes: Long
        get() = stagingBytes + expandedVertexBytes + metadataBytes + accelerationStorageBytes + instanceBytes + scratchBytes

    companion object {
        val EMPTY = AccelerationBuildCost(0, 0L, 0L, 0L, 0L, 0L, 0L)
    }
}

/** Geometry and opacity counts are frame targets; one oversized BLAS may run alone. Memory stays bounded. */
internal class AccelerationBuildPlanner(
    private val maxBuilds: Int,
    private val maxTriangles: Int,
    private val maxTransientBytes: Long,
    private val maxOpacityMicrotriangles: Long = SceneAcceleration.MAX_OPACITY_MICROTRIANGLES_PER_FRAME,
) {
    var builds: Int = 0
        private set
    var triangles: Int = 0
        private set
    var transientBytes: Long = 0L
        private set
    var opacityMicrotriangles: Long = 0L
        private set

    fun reserveTransient(bytes: Long): Boolean {
        require(bytes >= 0L) { "bytes must not be negative" }
        if (transientBytes > maxTransientBytes - bytes) return false
        transientBytes += bytes
        return true
    }

    fun admit(cost: AccelerationBuildCost, buildCount: Int = 1): Boolean {
        require(buildCount >= 0)
        if (maxBuilds <= 0 && buildCount > 0) return false
        if ((builds > 0 && builds + buildCount > maxBuilds) || (builds > 0 && (
                triangles.toLong() + cost.triangles > maxTriangles ||
                    opacityMicrotriangles > maxOpacityMicrotriangles - cost.opacityMicrotriangles
                )) ||
            transientBytes > maxTransientBytes - cost.transientBytes
        ) return false
        builds += buildCount
        triangles += cost.triangles
        transientBytes += cost.transientBytes
        opacityMicrotriangles += cost.opacityMicrotriangles
        return true
    }
}

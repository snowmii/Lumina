package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.CanonicalMeshSnapshot
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.MeshId
import me.snowmii.lumina.engine.geometry.Placement
import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.vklib.api.AccelerationStructure
import me.snowmii.vklib.api.BufferRange
import me.snowmii.vklib.api.GpuBarriers
import me.snowmii.vklib.api.GpuCompletionToken
import me.snowmii.vklib.api.GpuUploadArena
import me.snowmii.vklib.api.VulkanAlignments
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanMemory
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkPhysicalDevice
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import kotlin.math.max

internal fun geometryTableIndex(denseSectionIndex: Int, geometryIndex: Int): Int =
    denseSectionIndex * SceneAcceleration.MAX_SECTION_GEOMETRIES + geometryIndex

internal fun sectionHashCapacity(sectionCount: Int): Int {
    var capacity = 2
    while (capacity < sectionCount * 2) capacity = capacity shl 1
    return capacity
}

internal fun transientBuildDeviceAddress(baseAddress: Long, offset: Long): Long = baseAddress + offset

internal fun maxInstancesForRadius(sectionRadius: Int): Int {
    val diameter = 2 * max(sectionRadius, 0) + 1
    return diameter * diameter * diameter
}

internal fun shouldCullSection(
    key: Long,
    cameraSectionX: Int,
    cameraSectionY: Int,
    cameraSectionZ: Int,
    sectionRadius: Int,
    reachableSections: Set<Long>?,
): Boolean =
    reachableSections?.contains(key) == false ||
        kotlin.math.abs(SectionPos.x(key) - cameraSectionX) > sectionRadius ||
        kotlin.math.abs(SectionPos.y(key) - cameraSectionY) > sectionRadius ||
        kotlin.math.abs(SectionPos.z(key) - cameraSectionZ) > sectionRadius

internal inline fun sealUploadsIfAny(uploadCount: Int, seal: () -> Unit) {
    if (uploadCount > 0) seal()
}

internal fun canonicalLayerIsOpaque(layer: net.minecraft.client.renderer.chunk.ChunkSectionLayer): Boolean =
    layer == net.minecraft.client.renderer.chunk.ChunkSectionLayer.SOLID

/**
 * Per-section BLASes + scene TLAS for sections inside [LuminaConfig.hwAccelSectionRadius].
 *
 * Ownership: once a section mesh is uploaded, the BLAS lives only on the GPU.
 * CPU mesh is discarded. Rebuild only when that section's content revision changes
 * (or the BLAS is culled for leaving the accel radius).
 */
internal class SceneAcceleration(private val context: VulkanContext) : AutoCloseable {
    private val logger = LoggerFactory.getLogger("lumina-hwrt")
    private val device: VkDevice = context.requireVkDevice()
    private val physicalDevice: VkPhysicalDevice = context.requireVkPhysicalDevice()
    private val uploadArena = GpuUploadArena(context, UPLOAD_ARENA_BYTES)
    private val alignments = VulkanAlignments.query(device, physicalDevice)
    private val scratchAlign = alignments.scratch()

    init {
        BlasSizer.setContext(device, physicalDevice, alignments)
    }
    private val arenaUsage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
        VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
        VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
        KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or
        KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR
    private val persistentArena = GpuBufferArena(
        device, physicalDevice, PERSISTENT_ARENA_CHUNK_BYTES, arenaUsage, true, PERSISTENT_ARENA_BYTES,
    )
    private val transientArena = GpuBufferArena(
        device, physicalDevice, TRANSIENT_ARENA_BYTES, arenaUsage, true, TRANSIENT_ARENA_BYTES,
    )
    private val freeList = TokenFreeList()
    private val transientPlanner = TransientArenaPlanner(TRANSIENT_ARENA_BYTES)
    private val completionRing = CompletionRing(TLAS_RING_SIZE)
    private val frameSlots = arrayOfNulls<FrameSlot>(TLAS_RING_SIZE)
    private var committedFrameSlot = -1
    private var currentRingRadius = -1
    /** Immutable scene value; sync mutates only a successor copy. */
    private var committedScene = SceneSnapshot<CachedBlas>(emptyMap())
    private val committedBlas: Map<Long, CachedBlas> get() = committedScene.sections
    private val stateBlas: HashMap<Long, CachedBlas> get() = requireNotNull(txBlas) { "no acceleration transaction" }
    private val stateCanonicalMeshTable: GpuBufferArena.Slice? get() =
        if (txBlas != null) txCanonicalMeshTable else canonicalMeshTable
    // Prepare transaction. Committed fields above stay untouched until commitUploads.
    private var txBlas: HashMap<Long, CachedBlas>? = null
    private var txRingSlot = -1
    private var txInstanceCount = 0
    private var txGeometryTableBytes = 0L
    private var txScratch: GpuBufferArena.Slice? = null
    private var txScratchBytes = 0L
    private var txCameraSectionX = Int.MIN_VALUE
    private var txCameraSectionY = Int.MIN_VALUE
    private var txCameraSectionZ = Int.MIN_VALUE
    private var txQuickStamp = Long.MIN_VALUE
    private var txEnqueued = false
    private var txCompletionToken: GpuCompletionToken? = null
    private var txUploadCount = 0
    private var txPlannedTransientBytes = 0L
    private var txRebuilt = ArrayList<SectionAccelBuild>(64)
    private var txCulled = ArrayList<Long>(64)
    private val txCreatedCanonicalMeshes = ArrayList<MeshId>(64)
    private var cameraSectionX = Int.MIN_VALUE
    private var cameraSectionY = Int.MIN_VALUE
    private var cameraSectionZ = Int.MIN_VALUE
    private var lastQuickStamp = Long.MIN_VALUE
    private var commandPhaseSerial = 0L
    private val sortedInstanceScratch = ArrayList<CachedBlas>(256)
    private val rebuiltKeysScratch = ArrayList<SectionAccelBuild>(64)
    private val culledKeysScratch = ArrayList<Long>(64)
    /** Canonical source buffers live for one resource epoch and are shared by section BLASes. */
    private val canonicalGpu = HashMap<MeshId, CanonicalGpuMesh>()
    private val canonicalAttrChunks = ArrayList<CanonicalAttrChunk>()
    private val txCreatedCanonicalAttrChunks = ArrayList<CanonicalAttrChunk>()
    private val txCanonicalChunkUsedStarts = IdentityHashMap<CanonicalAttrChunk, Long>()
    private var canonicalMeshTable: GpuBufferArena.Slice? = null
    private var canonicalMeshTableSlots = 0
    private val retainedCanonicalMeshTables = ArrayList<GpuBufferArena.Slice>()
    private var txCanonicalMeshTable: GpuBufferArena.Slice? = null
    private var txCanonicalMeshTableSlots = 0
    private val txSupersededScratchBuffers = ArrayList<GpuBufferArena.Slice>()
    private val txSupersededCanonicalMeshTables = ArrayList<GpuBufferArena.Slice>()

    @Volatile
    var ready: Boolean = false
        private set
    fun tlasHandle(): Long = frameSlots.getOrNull(committedFrameSlot)?.tlasHandle ?: 0L
    fun geometryTableHandle(): Long = frameSlots.getOrNull(committedFrameSlot)?.geometryTableSlice?.handle() ?: 0L
    fun geometryTableOffset(): Long = frameSlots.getOrNull(committedFrameSlot)?.geometryTableSlice?.offset ?: 0L
    fun geometryTableSize(): Long = frameSlots.getOrNull(committedFrameSlot)?.activeGeometryTableSize ?: 0L

    fun debugSnapshot(): AccelDebugSnapshot {
        val blases = ArrayList<AccelDebugBlas>(committedBlas.size)
        for (entry in committedBlas.values) blases += entry.debugBounds
        return AccelDebugSnapshot(
            ready = ready && committedFrameSlot >= 0,
            tlasInstanceCount = committedBlas.size,
            cameraSectionMinX = SectionPos.sectionToBlockCoord(cameraSectionX),
            cameraSectionMinY = SectionPos.sectionToBlockCoord(cameraSectionY),
            cameraSectionMinZ = SectionPos.sectionToBlockCoord(cameraSectionZ),
            blases = blases,
        )
    }
    fun beginFrame() {
        freeList.collect(context.completedToken())
        transientPlanner.reclaim(context.completedToken())
    }

    fun pinCommittedScene(): SceneUse {
        val slot = frameSlots.getOrNull(committedFrameSlot) ?: error("no committed TLAS ring slot")
        slot.acquire()
        return SceneUse(slot::markSubmitted, slot::release)
    }

    internal class SceneUse internal constructor(
        private val submit: (GpuCompletionToken) -> Unit,
        private val release: () -> Unit,
    ) : AutoCloseable {
        fun markSubmitted(token: GpuCompletionToken) = submit(token)
        override fun close() = release()
    }

    /** Publish recorded build only after queue submission was accepted. */
    fun commitUploads() {
        val next = txBlas ?: return
        val completionToken = requireNotNull(txCompletionToken) { "acceleration transaction was not enqueued" }
        val previousScene = committedScene
        val successorScene = SceneSnapshot(next)
        successorScene.markUsed(completionToken)
        retireBuffer(txScratch)
        if (canonicalMeshTable !== txCanonicalMeshTable) canonicalMeshTable?.let(retainedCanonicalMeshTables::add)
        for (scratch in txSupersededScratchBuffers) retireBuffer(scratch)
        for (table in txSupersededCanonicalMeshTables) retireBuffer(table)
        committedScene = successorScene
        previousScene.release(freeList)
        if (txRingSlot >= 0) {
            if (txInstanceCount > 0) {
                val slot = requireNotNull(frameSlots[txRingSlot]) { "TLAS ring slot $txRingSlot missing" }
                slot.adopt(
                    successorScene.pin(),
                    completionToken,
                    txGeometryTableBytes,
                )
                committedFrameSlot = txRingSlot
            } else {
                committedFrameSlot = -1
            }
        }
        canonicalMeshTable = txCanonicalMeshTable
        canonicalMeshTableSlots = txCanonicalMeshTableSlots
        cameraSectionX = txCameraSectionX
        cameraSectionY = txCameraSectionY
        cameraSectionZ = txCameraSectionZ
        lastQuickStamp = txQuickStamp
        rebuiltKeysScratch.clear()
        rebuiltKeysScratch.addAll(txRebuilt)
        culledKeysScratch.clear()
        culledKeysScratch.addAll(txCulled)
        ready = committedFrameSlot >= 0 && committedBlas.isNotEmpty()
        clearTx()
    }

    /** Roll back a transaction without destroying resources already referenced by an enqueued command. */
    fun abandonUploads() {
        val next = txBlas ?: run {
            uploadArena.abortPending()
            transientPlanner.abort()
            return
        }
        transientPlanner.abort()
        if (txEnqueued) {
            retireEnqueuedTransaction(next)
            clearTx()
            rebuiltKeysScratch.clear()
            culledKeysScratch.clear()
            ready = committedFrameSlot >= 0 && committedBlas.isNotEmpty()
            lastQuickStamp = Long.MIN_VALUE
            return
        }
        uploadArena.abortPending()
        for ((key, value) in next) if (committedBlas[key] !== value) value.close()
        txScratch?.close()
        for (scratch in txSupersededScratchBuffers) scratch.destroy(device)
        if (txCanonicalMeshTable !== canonicalMeshTable) txCanonicalMeshTable?.destroy(device)
        for (table in txSupersededCanonicalMeshTables) table.destroy(device)
        for (id in txCreatedCanonicalMeshes) canonicalGpu.remove(id)
        for ((chunk, used) in txCanonicalChunkUsedStarts) chunk.used = used
        for (chunk in txCreatedCanonicalAttrChunks) {
            canonicalAttrChunks.remove(chunk)
            chunk.buffer.destroy(device)
        }
        clearTx()
        rebuiltKeysScratch.clear()
        culledKeysScratch.clear()
        ready = committedFrameSlot >= 0 && committedBlas.isNotEmpty()
        lastQuickStamp = Long.MIN_VALUE
    }

    private fun retireEnqueuedTransaction(next: Map<Long, CachedBlas>) {
        for ((key, value) in next) if (committedBlas[key] !== value) retireBlas(value)
        val token = txCompletionToken
        if (txRingSlot >= 0 && token != null) {
            completionRing.markUsed(txRingSlot, token)
        }
        retireBuffer(txScratch)
        for (scratch in txSupersededScratchBuffers) retireBuffer(scratch)
        if (txCanonicalMeshTable !== canonicalMeshTable) retireBuffer(txCanonicalMeshTable)
        for (table in txSupersededCanonicalMeshTables) retireBuffer(table)
        for (id in txCreatedCanonicalMeshes) canonicalGpu.remove(id)
        for ((chunk, used) in txCanonicalChunkUsedStarts) chunk.used = used
        for (chunk in txCreatedCanonicalAttrChunks) {
            canonicalAttrChunks.remove(chunk)
            retireBuffer(chunk.buffer)
        }
    }

    fun markTransactionEnqueued(token: GpuCompletionToken) {
        check(txBlas != null) { "cannot mark an empty acceleration transaction as enqueued" }
        sealUploadsIfAny(txUploadCount) { uploadArena.seal(token) }
        if (txPlannedTransientBytes > 0L) {
            transientPlanner.reserve(TransientClass.SCRATCH, txPlannedTransientBytes, 1L)
            transientPlanner.seal(token)
        }
        txEnqueued = true
        txCompletionToken = token
    }

    private fun clearTx() {
        txBlas = null
        txRingSlot = -1
        txInstanceCount = 0
        txGeometryTableBytes = 0L
        txScratch = null
        txScratchBytes = 0L
        txQuickStamp = Long.MIN_VALUE
        txCanonicalMeshTable = null
        txCanonicalMeshTableSlots = 0
        txEnqueued = false
        txCompletionToken = null
        txUploadCount = 0
        txPlannedTransientBytes = 0L
        txRebuilt.clear()
        txCulled.clear()
        txCreatedCanonicalMeshes.clear()
        txCreatedCanonicalAttrChunks.clear()
        txCanonicalChunkUsedStarts.clear()
        txSupersededScratchBuffers.clear()
        txSupersededCanonicalMeshTables.clear()
    }

    /**
     * @param pendingUploads section meshes that still live on the CPU and need a BLAS build.
     *   Already-resident BLASes are not listed — GPU owns those until revision changes or cull.
     */
    fun sync(
        pendingUploads: List<SectionBuildPacket>,
        pendingRetires: List<Long> = emptyList(),
        cameraSectionX: Int,
        cameraSectionY: Int,
        cameraSectionZ: Int,
        sectionRadius: Int,
        reachableSections: Set<Long>?,
        cmd: VkCommandBuffer,
    ): Boolean {
        if (!needsSync(
            cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius,
            pendingUploads.isNotEmpty() || pendingRetires.isNotEmpty(), reachableSections,
        )) return false

        val originChanged =
            cameraSectionX != this.cameraSectionX ||
                cameraSectionY != this.cameraSectionY ||
                cameraSectionZ != this.cameraSectionZ

        // Build against copy; committed state remains visible until commitUploads.
        txBlas = HashMap(committedBlas)
        txRingSlot = -1
        txInstanceCount = 0
        txGeometryTableBytes = 0L
        txScratch = null
        txScratchBytes = 0L
        txCanonicalMeshTable = canonicalMeshTable
        txCanonicalMeshTableSlots = canonicalMeshTableSlots
        txRebuilt.clear()
        txCulled.clear()

        var dirty = false
        for (key in pendingRetires) {
            if (stateBlas.remove(key) != null) {
                txCulled += key
                dirty = true
            }
        }

        var maxScratch = 0L
        val pendingRebuilds = ArrayList<BlasRebuild>(minOf(pendingUploads.size, MAX_BLAS_BUILDS_PER_FRAME))
        val buildPlanner = AccelerationBuildPlanner(
            MAX_BLAS_BUILDS_PER_FRAME,
            MAX_BLAS_TRIANGLES_PER_FRAME,
            (TRANSIENT_ARENA_BYTES - transientPlanner.liveBytes()).coerceAtLeast(0L),
        )
        val maximumNewInstances = minOf(pendingUploads.size, MAX_BLAS_BUILDS_PER_FRAME)
        val plannedInstanceCount = max(stateBlas.size + maximumNewInstances, 1)
        val plannedTlas = queryTlasSizing(plannedInstanceCount)
        check(buildPlanner.reserveTransient(
            budgetAligned(plannedTlas.scratchBytes, scratchAlign),
        )) { "transient frame budget cannot fit TLAS scratch" }
        try {
            for (originalInput in pendingUploads) {
                // Always admit nearest item; skip later oversized items rather than starving it.
                if (pendingRebuilds.size >= MAX_BLAS_BUILDS_PER_FRAME) break
                if (originalInput.epoch != GeometryStore.epoch()) continue
                val input = GeometryStore.withCurrentEpoch(originalInput.epoch) {
                    originalInput
                } ?: continue
                val inputTriangles = input.prepared.triangleCount
                val old = stateBlas[input.key]
                if (old != null && old.revision == input.revision) continue
                if (inputTriangles == 0) {
                    if (old != null) {
                        stateBlas.remove(input.key)
                        txCulled += input.key
                        dirty = true
                    }
                    txRebuilt += SectionAccelBuild(input.key, input.revision, input.epoch)
                    continue
                }
                if (input.sizing.scratchBytes > MAX_SCRATCH_BYTES) continue
                if (!buildPlanner.admit(input.cost)) continue
                val scratchOffset = VulkanMemory.alignUp(maxScratch, scratchAlign)
                maxScratch = scratchOffset + input.sizing.scratchBytes
                pendingRebuilds += BlasRebuild(
                    key = input.key,
                    input = input,
                    revision = input.revision,
                    debugBounds = input.debugBounds,
                    scratchOffset = scratchOffset,
                )
            }
            val instanceCount = stateBlas.size + pendingRebuilds.size
            val willBuildTlas = pendingRebuilds.isNotEmpty() || dirty || committedFrameSlot < 0 || originChanged
            if (willBuildTlas) {
                ensureRingSlots(sectionRadius, instanceCount)
                val ringSlot = completionRing.acquire(context.completedToken(), committedFrameSlot)
                if (ringSlot == null || frameSlots[ringSlot]?.inUse() == true) {
                    return false
                }
                txRingSlot = ringSlot
                maxScratch = max(maxScratch, queryTlasSizing(max(instanceCount, 1)).scratchBytes)
                ensureScratch(maxScratch)
            }
        } catch (failure: Throwable) {
            throw failure
        }

        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS).use {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS).use {
            var rebuildIndex = 0
            try {
                while (rebuildIndex < pendingRebuilds.size) {
                    val rebuild = pendingRebuilds[rebuildIndex++]
                    val built = buildBlas(
                        rebuild.input, rebuild.revision, rebuild.debugBounds,
                        scratchAddress(rebuild.scratchOffset), cmd,
                    )
                    stateBlas[rebuild.key] = built
                    txRebuilt += SectionAccelBuild(rebuild.key, rebuild.revision, rebuild.input.epoch)
                    dirty = true
                }
            } finally {
                while (rebuildIndex < pendingRebuilds.size) rebuildIndex++
            }
        }
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TLAS).use {
            if (dirty || committedFrameSlot < 0 || originChanged) {
                // Geometry-table writes and per-BLAS uploads become visible before tracing.
                if (pendingRebuilds.isNotEmpty()) {
                    // The per-BLAS barriers order successive builds; this one orders the
                    // completed BLAS writes before the dependent TLAS build.
                    GpuBarriers.afterAccelerationStructureBuild(cmd)
                }
                val ringSlot = txRingSlot
                check(ringSlot >= 0) { "TLAS build has no acquired ring slot" }
                buildTlas(cmd, requireNotNull(frameSlots[ringSlot]), cameraSectionX, cameraSectionY, cameraSectionZ)
            }
        }
        txCameraSectionX = cameraSectionX
        txCameraSectionY = cameraSectionY
        txCameraSectionZ = cameraSectionZ
        txQuickStamp = quickStamp(cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius)
        txPlannedTransientBytes = buildPlanner.transientBytes
        return true
    }

    /** Drop every GPU BLAS/TLAS (level change). Resources are retired, not freed mid-frame. */
    fun invalidateAll() {
        check(txBlas == null) { "cannot invalidate during acceleration transaction" }
        val previousScene = committedScene
        committedScene = SceneSnapshot(emptyMap())
        previousScene.release(freeList)
        for (slot in frameSlots) {
            slot?.releaseSnapshot()
        }
        committedFrameSlot = -1
        rebuiltKeysScratch.clear()
        culledKeysScratch.clear()
        lastQuickStamp = Long.MIN_VALUE
        ready = false
    }

    /** Atlas/model reload: drop in-flight build, retire canonical GPU sources on token. */
    fun prepareResourceReload() {
        if (txBlas != null) abandonUploads()
        freeList.collect(context.completedToken())
        invalidateAll()
        destroyRingSlots()
        for (chunk in canonicalAttrChunks) retireBuffer(chunk.buffer)
        retireBuffer(canonicalMeshTable)
        retainedCanonicalMeshTables.forEach(::retireBuffer)
        canonicalGpu.clear()
        canonicalAttrChunks.clear()
        retainedCanonicalMeshTables.clear()
        canonicalMeshTable = null
        canonicalMeshTableSlots = 0
    }

    /** Section keys whose BLAS was (re)built or retired empty this sync — CPU may drop those meshes. */
    fun takeRebuiltKeys(): List<SectionAccelBuild> {
        if (rebuiltKeysScratch.isEmpty()) return emptyList()
        val out = ArrayList(rebuiltKeysScratch)
        rebuiltKeysScratch.clear()
        return out
    }

    /** Sections whose GPU BLAS was culled — CPU must recapture before they can re-enter HW radius. */
    fun takeCulledKeys(): List<Long> {
        if (culledKeysScratch.isEmpty()) return emptyList()
        val out = ArrayList(culledKeysScratch)
        culledKeysScratch.clear()
        return out
    }

    fun residentKeys(): Set<Long> = committedBlas.keys
    fun isResidentUpToDate(key: Long, revision: Int): Boolean = committedBlas[key]?.revision == revision

    fun availableTransientBytes(): Long {
        val plannedInstanceCount = max(committedBlas.size + MAX_BLAS_BUILDS_PER_FRAME, 1)
        val plannedTlas = queryTlasSizing(plannedInstanceCount)
        val reserved = budgetAligned(plannedTlas.scratchBytes, scratchAlign)
        return (TRANSIENT_ARENA_BYTES - transientPlanner.liveBytes() - reserved).coerceAtLeast(0L)
    }

    fun needsSync(
        cameraSectionX: Int,
        cameraSectionY: Int,
        cameraSectionZ: Int,
        sectionRadius: Int,
        hasPendingUploads: Boolean,
        reachableSections: Set<Long>?,
    ): Boolean {
        if (hasPendingUploads) return true
        if (reachableSections != null && committedBlas.keys.any { it !in reachableSections }) return true
        if (committedBlas.isNotEmpty() && committedFrameSlot < 0) return true
        return quickStamp(cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius) != lastQuickStamp
    }

    private fun quickStamp(
        cameraSectionX: Int,
        cameraSectionY: Int,
        cameraSectionZ: Int,
        sectionRadius: Int,
    ): Long {
        var stamp = SectionPos.asLong(cameraSectionX, cameraSectionY, cameraSectionZ)
        stamp = stamp * 31L + sectionRadius
        return stamp
    }

    private fun buildTlas(
        cmd: VkCommandBuffer,
        slot: FrameSlot,
        cameraSectionX: Int,
        cameraSectionY: Int,
        cameraSectionZ: Int,
    ) {
        val allInstanceKeys = stateBlas.keys.toLongArray().apply { sort() }
        val instanceLimit = System.getenv(TLAS_INSTANCE_LIMIT_ENV)?.toIntOrNull()
            ?.coerceIn(0, allInstanceKeys.size)
            ?: allInstanceKeys.size
        val instanceKeys = allInstanceKeys.copyOf(instanceLimit)
        val instanceEntries = sortedBlasInstances(instanceKeys)
        if (instanceEntries.isEmpty()) {
            txInstanceCount = 0
            return
        }
        buildPerFrameTables(cmd, slot, instanceKeys, instanceEntries)
        if (System.getenv(TRACE_TLAS_ENV) == "1") {
            logger.warn(
                "[DEBUG-TLAS] inputs allInstances={} selectedInstances={} instanceBytes={}",
                allInstanceKeys.size,
                instanceEntries.size,
                instanceEntries.size * 64L,
            )
            for (i in instanceEntries.indices) {
                logger.warn(
                    "[DEBUG-TLAS] instance={} key={} slot={} blasHandle={} blasAddress={} triangles={} geometries={}",
                    i,
                    instanceKeys[i],
                    i,
                    instanceEntries[i].handle,
                    instanceEntries[i].address,
                    instanceEntries[i].triangleCount,
                    instanceEntries[i].geometryCount,
                )
            }
        }

        traceCommandPhase(
            "TLAS_INSTANCE_UPLOAD",
            "instances=${instanceEntries.size} bytes=${instanceEntries.size * 64L} " +
                "origin=$cameraSectionX,$cameraSectionY,$cameraSectionZ",
        )
        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
            val bytes = instanceEntries.size * 64L
            uploadInto(cmd, slot.instancesSlice, 0L, bytes) { host ->
                val originX = SectionPos.sectionToBlockCoord(cameraSectionX)
                val originY = SectionPos.sectionToBlockCoord(cameraSectionY)
                val originZ = SectionPos.sectionToBlockCoord(cameraSectionZ)
                for (i in instanceEntries.indices) {
                    val blas = instanceEntries[i]
                    val sectionKey = instanceKeys[i]
                    // BLAS vertices are section-local; move each section into camera-relative ray space.
                    translate(
                        host,
                        SectionPos.sectionToBlockCoord(SectionPos.x(sectionKey)).toFloat() - originX,
                        SectionPos.sectionToBlockCoord(SectionPos.y(sectionKey)).toFloat() - originY,
                        SectionPos.sectionToBlockCoord(SectionPos.z(sectionKey)).toFloat() - originZ,
                    )
                    host.putInt((0xFF shl 24) or (i and 0xFFFFFF))
                    host.putInt(KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR shl 24)
                    host.putLong(blas.address)
                }
            }
            GpuBarriers.afterTransfer(cmd)
        }

        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_TLAS).use {
            MemoryStack.stackPush().use { stack ->
                val geom = VkAccelerationStructureGeometryKHR.calloc(1, stack)
                geom[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                geom[0].geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
                // Opacity comes from BLAS geometry flags (cutout/glass must stay non-opaque).
                geom[0].flags(0)
                val instanceAddress = slot.instancesSlice.deviceAddress(device)
                alignments.requireInstanceDataAddress(instanceAddress)
                geom[0].geometry().instances()
                    .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
                    .arrayOfPointers(false)
                    .data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(instanceAddress))

                val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
                info[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                    .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                    .flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                    .mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                    .geometryCount(1).pGeometries(geom)

                val sizes = sizes(stack, info[0], instanceEntries.size)
                ensureScratch(sizes.buildScratchSize())
                info[0].dstAccelerationStructure(slot.tlasHandle)
                info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress()))
                val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                range[0].primitiveCount(instanceEntries.size).primitiveOffset(0).firstVertex(0).transformOffset(0)
                traceCommandPhase(
                    "TLAS_BUILD",
                    "instances=${instanceEntries.size} tlas=${slot.tlasHandle} " +
                        "scratch=${scratchAddress()} scratchBytes=$txScratchBytes",
                )
                KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, stack.pointers(range.address()))
                GpuBarriers.afterAccelerationStructureBuild(cmd)
            }
        }
        txInstanceCount = instanceEntries.size
    }

    private fun sortedBlasInstances(keys: LongArray): List<CachedBlas> {
        sortedInstanceScratch.clear()
        for (key in keys) sortedInstanceScratch += stateBlas.getValue(key)
        return sortedInstanceScratch
    }

    private fun buildBlas(
        input: SectionAccelInput,
        revision: Int,
        debugBounds: AccelDebugBlas,
        buildScratchAddress: Long,
        cmd: VkCommandBuffer,
    ): CachedBlas {
        check(GeometryStore.epoch() == input.epoch) { "geometry epoch changed before building section ${input.key}" }
        var fallbackAttrs: GpuBufferArena.Slice? = null
        var shadingDevice: GpuBufferArena.Slice? = null
        var placementsDevice: GpuBufferArena.Slice? = null
        var primitiveRefsDevice: GpuBufferArena.Slice? = null
        var positionsDevice: GpuBufferArena.Slice? = null
        var lightCellsDevice: GpuBufferArena.Slice? = null
        var accelerationStorage: GpuBufferArena.Slice? = null
        var acceleration: AccelerationStructure? = null
        try {
            val placements = input.geometry.placements
            check(placements.size < MAX_CANONICAL_PLACEMENT_REF) {
                "section has ${placements.size} placements; canonical reference limit is ${MAX_CANONICAL_PLACEMENT_REF - 1}"
            }
            placements.forEach { ensureCanonicalMesh(it.meshId, input.prepared.meshes.getValue(it.meshId), cmd) }
            val flattened = input.prepared
            traceCommandPhase(
                "BLAS_UPLOAD",
                "section=${input.key} revision=$revision triangles=${flattened.triangleCount} " +
                    "geometries=${flattened.geometryCounts.contentToString()}",
            )
            if (input.geometry.shading.isNotEmpty()) {
                shadingDevice = uploadFloatArray(cmd, input.geometry.shading, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
            }
            lightCellsDevice = uploadByteArray(
                cmd, input.lightCells,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
            )
            if (input.accel.triangleCount > 0) {
                fallbackAttrs = uploadFloatArray(
                    cmd,
                    input.accel.attrs,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                )
            }
            positionsDevice = uploadFloatArray(
                cmd,
                flattened.vertices,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                    VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
                    KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
            )
            primitiveRefsDevice = uploadIntArray(
                cmd,
                flattened.primitiveRefs,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
            )
            placementsDevice = uploadPlacements(cmd, placements)
            GpuBarriers.afterTransfer(cmd)
            val result = MemoryStack.stackPush().use { stack ->
                val geometryCount = flattened.geometryCounts.size
                val geom = VkAccelerationStructureGeometryKHR.calloc(geometryCount, stack)
                val ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(geometryCount, stack)
                val tableRecords = ArrayList<GeometryTableRecord>(geometryCount)
                val positionAddress = requireNotNull(positionsDevice).deviceAddress(device)
                val refsAddress = requireNotNull(primitiveRefsDevice).deviceAddress(device)
                val placementsAddress = requireNotNull(placementsDevice).deviceAddress(device)
                val fallbackAddress = fallbackAttrs?.deviceAddress(device) ?: 0L
                val shadingAddress = shadingDevice?.deviceAddress(device) ?: 0L
                val lightCellsAddress = lightCellsDevice.deviceAddress(device)
                var vertexBase = 0
                var refBase = 0
                for (i in flattened.geometryCounts.indices) {
                    val opaque = i == 0 && flattened.opaqueTriCount > 0
                    val count = flattened.geometryCounts[i]
                    fillTriangleGeom(
                        stack,
                        geom[i],
                        positionAddress + vertexBase * 12L,
                        count * 3 - 1,
                        opaque,
                    )
                    ranges[i].primitiveCount(count).primitiveOffset(0).firstVertex(0).transformOffset(0)
                    tableRecords += GeometryTableRecord(
                        refsAddress,
                        placementsAddress,
                        fallbackAddress,
                        shadingAddress,
                        positionAddress,
                        lightCellsAddress,
                        refBase,
                        count,
                        0,
                        revision,
                        input.sectionX,
                        input.sectionY,
                        input.sectionZ,
                    )
                    vertexBase += count * 3
                    refBase += count
                }
                val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
            info[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                .flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                .mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .geometryCount(geometryCount).pGeometries(geom)
            accelerationStorage = persistentArena.allocate(
                input.sizing.storageBytes,
                alignments.accelerationStructureStorage(),
            )
            acceleration = AccelerationStructure.createOnRange(
                device,
                physicalDevice,
                accelerationStorage.range,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
            )
            info[0].dstAccelerationStructure(acceleration.handle())
            info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(buildScratchAddress))
                val pRanges = stack.mallocPointer(geometryCount)
                for (i in 0..<geometryCount) pRanges.put(i, ranges.address(i))
                traceCommandPhase(
                    "BLAS_BUILD",
                    "section=${input.key} revision=$revision blas=${acceleration.handle()} " +
                        "address=${acceleration.deviceAddress()} geometries=${flattened.geometryCounts.contentToString()} " +
                        "scratch=${scratchAddress()} scratchBytes=$txScratchBytes",
                )
                KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, pRanges)
                    CachedBlas(
                        acceleration,
                        requireNotNull(accelerationStorage),
                        revision,
                        fallbackAttrs,
                        shadingDevice,
                        placementsDevice,
                        primitiveRefsDevice,
                        positionsDevice,
                        lightCellsDevice,
                        tableRecords,
                        flattened.opaqueTriCount,
                        flattened.geometryCounts.sum(),
                        flattened.geometryCounts.size,
                        debugBounds,
                    )
            }
            acceleration = null
            accelerationStorage = null
            fallbackAttrs = null
            shadingDevice = null
            placementsDevice = null
            primitiveRefsDevice = null
            positionsDevice = null
            lightCellsDevice = null
            return result
        } finally {
            acceleration?.destroy()
            accelerationStorage?.close()
            fallbackAttrs?.close()
            shadingDevice?.destroy(device)
            placementsDevice?.destroy(device)
            primitiveRefsDevice?.destroy(device)
            positionsDevice?.destroy(device)
            lightCellsDevice?.destroy(device)
        }
    }

    private fun budgetAligned(size: Long, alignment: Long): Long =
        if (size == 0L) 0L else VulkanMemory.alignUp(max(size, Int.SIZE_BYTES.toLong()), alignment)

    private fun queryTlasSizing(instanceCount: Int): BlasSizing = MemoryStack.stackPush().use { stack ->
        val geom = VkAccelerationStructureGeometryKHR.calloc(1, stack)
        geom[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
        geom[0].geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
        geom[0].flags(0)
        geom[0].geometry().instances()
            .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
            .arrayOfPointers(false)
        val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
            .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
            .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
            .flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
            .mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
            .geometryCount(1).pGeometries(geom)
        val result = sizes(stack, info, instanceCount)
        BlasSizing(result.buildScratchSize(), result.accelerationStructureSize())
    }

    private fun sizes(stack: MemoryStack, info: VkAccelerationStructureBuildGeometryInfoKHR, count: Int) =
        sizes(stack, info, stack.ints(count))

    private fun sizes(stack: MemoryStack, info: VkAccelerationStructureBuildGeometryInfoKHR, counts: java.nio.IntBuffer) =
        VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
            .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
            .also {
                KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR(
                    device,
                    KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                    info,
                    counts,
                    it,
                )
            }


    private fun translate(b: ByteBuffer, tx: Float, ty: Float, tz: Float) {
        b.putFloat(1f)
        b.putFloat(0f)
        b.putFloat(0f)
        b.putFloat(tx)
        b.putFloat(0f)
        b.putFloat(1f)
        b.putFloat(0f)
        b.putFloat(ty)
        b.putFloat(0f)
        b.putFloat(0f)
        b.putFloat(1f)
        b.putFloat(tz)
    }


    private fun ensureCanonicalMesh(id: MeshId, snapshot: CanonicalMeshSnapshot, cmd: VkCommandBuffer): CanonicalGpuMesh {
        canonicalGpu[id]?.let { return it }
        val mesh = snapshot.mesh
        val bytes = max(Float.SIZE_BYTES.toLong(), snapshot.attributes.size * Float.SIZE_BYTES.toLong())
        // Never append transaction data to a committed chunk: a post-enqueue rollback
        // cannot safely undo the write while an earlier submission may still read it.
        val chunk = txCreatedCanonicalAttrChunks.lastOrNull()?.takeIf { it.remaining >= bytes } ?: run {
            val capacity = max(CANONICAL_MESH_CHUNK_BYTES, bytes)
            val created = CanonicalAttrChunk(
                persistentArena.allocate(capacity, alignments.bufferDeviceAddress()),
                capacity,
            )
            canonicalAttrChunks += created
            txCreatedCanonicalAttrChunks += created
            created
        }
        txCanonicalChunkUsedStarts.putIfAbsent(chunk, chunk.used)
        val offset = chunk.used
        chunk.used += bytes
        uploadInto(cmd, chunk.buffer, offset, bytes) { dst ->
            dst.asFloatBuffer().put(snapshot.attributes)
            dst.position(bytes.toInt())
        }
        val result = CanonicalGpuMesh(
            chunk.buffer.deviceAddress(device) + offset,
            mesh.primitiveCount,
            mesh.flags,
        )
        canonicalGpu[id] = result
        txCreatedCanonicalMeshes += id
        ensureCanonicalMeshTable(cmd, id.value + 1)
        updateCanonicalMeshTable(cmd, id.value, result)
        return result
    }

    private fun ensureCanonicalMeshTable(cmd: VkCommandBuffer, requiredMeshes: Int) {
        if (
            stateCanonicalMeshTable != null &&
            txCanonicalMeshTable !== canonicalMeshTable &&
            txCanonicalMeshTableSlots >= requiredMeshes
        ) return
        val slots = max(requiredMeshes, max(256, txCanonicalMeshTableSlots * 2))
        val replacement = persistentArena.allocate(
            slots * CANONICAL_MESH_INFO_BYTES,
            alignments.bufferDeviceAddress(),
        )
        stateCanonicalMeshTable?.let { old ->
            MemoryStack.stackPush().use { stack ->
                GpuBarriers.afterTransfer(cmd)
                val region = VkBufferCopy.calloc(1, stack)
                region[0].srcOffset(old.offset).dstOffset(replacement.offset)
                    .size(txCanonicalMeshTableSlots * CANONICAL_MESH_INFO_BYTES)
                VK10.vkCmdCopyBuffer(cmd, old.handle(), replacement.handle(), region)
            }
            if (old !== canonicalMeshTable) txSupersededCanonicalMeshTables += old
        }
        txCanonicalMeshTable = replacement
        txCanonicalMeshTableSlots = slots
    }

    private fun updateCanonicalMeshTable(cmd: VkCommandBuffer, id: Int, mesh: CanonicalGpuMesh) {
        val table = requireNotNull(stateCanonicalMeshTable) { "canonical mesh table not allocated" }
        uploadInto(cmd, table, id * CANONICAL_MESH_INFO_BYTES, CANONICAL_MESH_INFO_BYTES) { host ->
            host.putLong(mesh.attributeAddress)
                .putInt(0)
                .putInt(mesh.primitiveCount)
                .putInt(mesh.flags)
                .putInt(0)
        }
    }

    private fun uploadFloatArray(cmd: VkCommandBuffer, data: FloatArray, usage: Int): GpuBufferArena.Slice =
        uploadToDevice(cmd, (data.size * 4).coerceAtLeast(4).toLong(), usage) { dst ->
            dst.asFloatBuffer().put(data)
            dst.position(data.size * 4)
        }

    private fun uploadIntArray(cmd: VkCommandBuffer, data: IntArray, usage: Int): GpuBufferArena.Slice =
        uploadToDevice(cmd, (data.size * Int.SIZE_BYTES).coerceAtLeast(Int.SIZE_BYTES).toLong(), usage) { dst ->
            dst.asIntBuffer().put(data)
            dst.position(data.size * Int.SIZE_BYTES)
        }

    private fun uploadByteArray(cmd: VkCommandBuffer, data: ByteArray, usage: Int): GpuBufferArena.Slice =
        uploadToDevice(cmd, data.size.coerceAtLeast(Int.SIZE_BYTES).toLong(), usage) { dst -> dst.put(data) }

    private fun uploadPlacements(cmd: VkCommandBuffer, placements: Array<Placement>): GpuBufferArena.Slice =
        uploadToDevice(
            cmd,
            (placements.size * PLACEMENT_INFO_BYTES.toInt()).coerceAtLeast(PLACEMENT_INFO_BYTES.toInt()).toLong(),
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
        ) { dst ->
            for (placement in placements) {
                dst.putInt(placement.meshId.value)
                dst.putInt(placement.shadingOffset)
                dst.putInt(if (placement.outputLayer == net.minecraft.client.renderer.chunk.ChunkSectionLayer.TRANSLUCENT) 1 else 0)
                dst.putInt(0)
            }
        }

    private fun uploadInto(
        cmd: VkCommandBuffer,
        buffer: GpuBufferArena.Slice,
        offset: Long,
        size: Long,
        fill: (ByteBuffer) -> Unit,
    ) {
        uploadArena.upload(
            cmd,
            BufferRange(buffer.buffer, buffer.offset + offset, size),
            Int.SIZE_BYTES.toLong(),
            fill,
        )
        txUploadCount++
    }

    /** Persistent upload ring replaces one staging allocation per upload. */
    private fun uploadToDevice(
        cmd: VkCommandBuffer,
        size: Long,
        deviceUsage: Int,
        fill: (ByteBuffer) -> Unit,
    ): GpuBufferArena.Slice = allocDevice(size, deviceUsage).also { uploadInto(cmd, it, 0L, size, fill) }

    private fun ensureScratch(needed: Long) {
        // Padding lets scratchAddress align inside allocation.
        val neededWithAlign = needed + scratchAlign - 1L
        if (neededWithAlign > MAX_SCRATCH_BYTES) {
            error("AS scratch needed ${neededWithAlign}B exceeds cap ${MAX_SCRATCH_BYTES}B")
        }
        if (txScratch != null && txScratchBytes >= neededWithAlign) return
        val grown = max(neededWithAlign, max(txScratchBytes, 256L * 1024L))
        txScratchBytes = grown.coerceAtMost(MAX_SCRATCH_BYTES)
        val previousTxScratch = txScratch
        val replacement = allocTransient(txScratchBytes, scratchAlign)
        txScratch = replacement
        if (previousTxScratch != null) {
            // Earlier commands in this transaction may still reference this scratch
            // allocation. Keep it alive until the transaction's submission completes.
            txSupersededScratchBuffers += previousTxScratch
        }
    }

    /** Scratch BDA aligned to minAccelerationStructureScratchOffsetAlignment. */
    private fun scratchAddress(offset: Long = 0L): Long {
        val buf = txScratch ?: error("AS scratch buffer missing")
        return (buf.deviceAddress(device) + offset).also(alignments::requireScratchAddress)
    }

    private fun allocDevice(size: Long, @Suppress("UNUSED_PARAMETER") usage: Int): GpuBufferArena.Slice =
        persistentArena.allocate(size, alignments.bufferDeviceAddress())

    private fun allocTransient(size: Long, alignment: Long): GpuBufferArena.Slice =
        transientArena.allocate(size, alignment)

    private fun traceCommandPhase(phase: String, details: String) {
        if (System.getenv(TRACE_AS_PHASE_ENV) != "1") return
        commandPhaseSerial++
        logger.warn("[DEBUG-AS-PHASE] serial={} phase={} {}", commandPhaseSerial, phase, details)
    }

    private fun allocPersistent(size: Long, alignment: Long): GpuBufferArena.Slice =
        persistentArena.allocate(size, alignment)

    private fun ensureRingSlots(sectionRadius: Int, neededInstances: Int) {
        val maxRadiusInstances = maxInstancesForRadius(sectionRadius)
        val targetCapacity = max(maxRadiusInstances, neededInstances).coerceAtLeast(64)
        val currentSlot = frameSlots[0]
        if (currentSlot != null && currentSlot.capacity >= targetCapacity && currentRingRadius == sectionRadius) {
            return
        }
        destroyRingSlots()
        currentRingRadius = sectionRadius
        for (i in 0..<TLAS_RING_SIZE) {
            frameSlots[i] = allocateFrameSlot(i, targetCapacity)
        }
    }

    private fun destroyRingSlots() {
        for (i in 0..<TLAS_RING_SIZE) {
            val slot = frameSlots[i]
            frameSlots[i] = null
            if (slot != null) {
                freeList.retire(retirementToken()) { slot.close() }
            }
        }
        committedFrameSlot = -1
        currentRingRadius = -1
    }

    private fun allocateFrameSlot(index: Int, capacity: Int): FrameSlot {
        val tlasSizing = queryTlasSizing(capacity)
        val storage = allocPersistent(
            tlasSizing.storageBytes,
            alignments.accelerationStructureStorage(),
        )
        val tlas = try {
            AccelerationStructure.createOnRange(
                device,
                physicalDevice,
                storage.range,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
            )
        } catch (failure: Throwable) {
            storage.close()
            throw failure
        }
        var instancesBuf: GpuBufferArena.Slice? = null
        var geometryTableBuf: GpuBufferArena.Slice? = null
        var canonicalPointerBuf: GpuBufferArena.Slice? = null
        try {
            instancesBuf = allocPersistent(
                budgetAligned(capacity * 64L, alignments.instanceData()),
                alignments.instanceData(),
            )
            geometryTableBuf = allocPersistent(
                budgetAligned(capacity * MAX_SECTION_GEOMETRIES * GEOMETRY_INFO_BYTES, alignments.bufferDeviceAddress()),
                alignments.bufferDeviceAddress(),
            )
            canonicalPointerBuf = allocPersistent(
                budgetAligned(Long.SIZE_BYTES.toLong(), alignments.bufferDeviceAddress()),
                alignments.bufferDeviceAddress(),
            )
            return FrameSlot(
                index = index,
                storage = storage,
                tlasAs = tlas,
                instancesBuf = instancesBuf,
                geometryTableBuf = geometryTableBuf,
                canonicalPointerBuf = canonicalPointerBuf,
                capacity = capacity,
            )
        } catch (failure: Throwable) {
            canonicalPointerBuf?.close()
            geometryTableBuf?.close()
            instancesBuf?.close()
            tlas.destroy()
            storage.close()
            throw failure
        }
    }

    private fun buildPerFrameTables(
        cmd: VkCommandBuffer,
        slot: FrameSlot,
        keys: LongArray,
        entries: List<CachedBlas>,
    ) {
        val canonicalAddress = stateCanonicalMeshTable?.deviceAddress(device) ?: 0L
        uploadInto(cmd, slot.canonicalPointerSlice, 0L, Long.SIZE_BYTES.toLong()) {
            it.putLong(canonicalAddress)
        }
        val pointerAddress = slot.canonicalPointerSlice.deviceAddress(device)
        val recordCount = entries.size * MAX_SECTION_GEOMETRIES
        val tableBytes = recordCount * GEOMETRY_INFO_BYTES
        uploadInto(cmd, slot.geometryTableSlice, 0L, tableBytes) { host ->
            for (entry in entries) {
                for (geometry in 0..<MAX_SECTION_GEOMETRIES) {
                    val record = entry.tableRecords.getOrNull(geometry)
                    if (record == null) {
                        repeat((GEOMETRY_INFO_BYTES / Long.SIZE_BYTES).toInt()) { host.putLong(0L) }
                        continue
                    }
                    host.putLong(record.primitiveRefsAddress)
                        .putLong(record.placementsAddress)
                        .putLong(pointerAddress)
                        .putLong(record.fallbackAttrsAddress)
                        .putLong(record.shadingAddress)
                        .putLong(record.positionAddress)
                        .putLong(record.lightCellsAddress)
                    host.putInt(record.primitiveRefBase).putInt(record.primitiveCount)
                        .putInt(record.flags).putInt(record.revision)
                        .putInt(record.sectionX).putInt(record.sectionY).putInt(record.sectionZ).putInt(0)
                }
            }
        }
        txGeometryTableBytes = tableBytes
    }

    private fun retirementToken(): GpuCompletionToken = txCompletionToken ?: context.lastSubmittedToken()

    private fun retireBlas(blas: CachedBlas) {
        freeList.retire(retirementToken()) { blas.close() }
    }

    private fun retireBuffer(buf: GpuBufferArena.Slice?) {
        if (buf != null) freeList.retire(retirementToken()) { buf.close() }
    }

    override fun close() {
        // ponytail: shutdown-only idle; gameplay paths retire on completion tokens.
        if (txEnqueued) {
            context.waitForDeviceIdle()
            context.completeAfterDeviceIdle()
        }
        abandonUploads()
        context.waitForDeviceIdle()
        context.completeAfterDeviceIdle()
        val previousScene = committedScene
        committedScene = SceneSnapshot(emptyMap())
        previousScene.release(freeList)
        freeList.collect(context.completedToken())
        for (i in 0..<TLAS_RING_SIZE) {
            val slot = frameSlots[i]
            frameSlots[i] = null
            slot?.close()
        }
        committedFrameSlot = -1
        currentRingRadius = -1
        canonicalMeshTable?.destroy(device)
        canonicalMeshTable = null
        retainedCanonicalMeshTables.forEach { it.destroy(device) }
        retainedCanonicalMeshTables.clear()
        canonicalAttrChunks.forEach { it.buffer.destroy(device) }
        canonicalGpu.clear()
        canonicalAttrChunks.clear()
        freeList.collect(GpuCompletionToken(Long.MAX_VALUE, Long.MAX_VALUE))
        uploadArena.close()
        transientArena.close()
        persistentArena.close()
        lastQuickStamp = Long.MIN_VALUE
        BlasSizer.clear()
        ready = false
    }

    internal inner class CachedBlas(
        acceleration: AccelerationStructure,
        storage: GpuBufferArena.Slice,
        val revision: Int,
        private val fallbackAttrs: GpuBufferArena.Slice?,
        private val shading: GpuBufferArena.Slice?,
        private val placements: GpuBufferArena.Slice?,
        private val primitiveRefs: GpuBufferArena.Slice?,
        private val positions: GpuBufferArena.Slice?,
        private val lightCells: GpuBufferArena.Slice?,
        val tableRecords: List<GeometryTableRecord>,
        val opaqueTriCount: Int,
        val triangleCount: Int,
        val geometryCount: Int,
        val debugBounds: AccelDebugBlas,
    ) : SnapshotResource(context.lastSubmittedToken()), AutoCloseable {
        private var acceleration: AccelerationStructure? = acceleration
        private var storage: GpuBufferArena.Slice? = storage
        val handle: Long get() = requireNotNull(acceleration).handle()
        val address: Long get() = requireNotNull(acceleration).deviceAddress()

        override fun destroyResource() = close()

        override fun close() {
            val ownedAcceleration = acceleration ?: return
            acceleration = null
            ownedAcceleration.destroy()
            storage?.close()
            storage = null
            fallbackAttrs?.destroy(device)
            shading?.destroy(device)
            placements?.destroy(device)
            primitiveRefs?.destroy(device)
            positions?.destroy(device)
            lightCells?.destroy(device)
        }
    }

    private inner class FrameSlot(
        val index: Int,
        private val storage: GpuBufferArena.Slice,
        private val tlasAs: AccelerationStructure,
        private val instancesBuf: GpuBufferArena.Slice,
        private val geometryTableBuf: GpuBufferArena.Slice,
        private val canonicalPointerBuf: GpuBufferArena.Slice,
        val capacity: Int,
    ) : AutoCloseable {
        private var leases = 0
        private var closed = false
        private var pinnedSnapshot: SceneSnapshot.Pin<CachedBlas>? = null
        var activeGeometryTableSize: Long = 0L
            private set

        val tlasHandle: Long get() = tlasAs.handle()
        val storageSlice: GpuBufferArena.Slice get() = storage
        val instancesSlice: GpuBufferArena.Slice get() = instancesBuf
        val geometryTableSlice: GpuBufferArena.Slice get() = geometryTableBuf
        val canonicalPointerSlice: GpuBufferArena.Slice get() = canonicalPointerBuf

        @Synchronized fun acquire() {
            check(!closed) { "TLAS ring slot is closed" }
            leases++
        }
        @Synchronized fun release() {
            check(leases > 0) { "TLAS ring slot has no lease" }
            leases--
        }
        @Synchronized fun inUse(): Boolean = leases != 0
        @Synchronized fun markSubmitted(token: GpuCompletionToken) {
            check(!closed && leases > 0) { "TLAS ring slot is not pinned" }
            completionRing.markUsed(index, token)
            pinnedSnapshot?.markSubmitted(token)
        }
        @Synchronized fun adopt(
            newPin: SceneSnapshot.Pin<CachedBlas>,
            token: GpuCompletionToken,
            geomTableSize: Long,
        ) {
            check(!closed) { "TLAS ring slot is closed" }
            val oldPin = pinnedSnapshot
            pinnedSnapshot = newPin
            oldPin?.close(freeList)
            activeGeometryTableSize = geomTableSize
            completionRing.markUsed(index, token)
            newPin.markSubmitted(token)
        }
        @Synchronized fun releaseSnapshot() {
            val oldPin = pinnedSnapshot
            pinnedSnapshot = null
            oldPin?.close(freeList)
        }
        @Synchronized override fun close() {
            check(leases == 0) { "cannot destroy pinned TLAS ring slot" }
            if (closed) return
            closed = true
            releaseSnapshot()
            tlasAs.destroy()
            storage.close()
            instancesBuf.close()
            geometryTableBuf.close()
            canonicalPointerBuf.close()
        }
    }

    private class BlasRebuild(
        val key: Long,
        val input: SectionBuildPacket,
        val revision: Int,
        val debugBounds: AccelDebugBlas,
        val scratchOffset: Long,
    )

    internal data class GeometryTableRecord(
        val primitiveRefsAddress: Long,
        val placementsAddress: Long,
        val fallbackAttrsAddress: Long,
        val shadingAddress: Long,
        val positionAddress: Long,
        val lightCellsAddress: Long,
        val primitiveRefBase: Int,
        val primitiveCount: Int,
        val flags: Int,
        val revision: Int,
        val sectionX: Int,
        val sectionY: Int,
        val sectionZ: Int,
    )

    private data class CanonicalGpuMesh(
        val attributeAddress: Long,
        val primitiveCount: Int,
        val flags: Int,
    )

    private class CanonicalAttrChunk(
        val buffer: GpuBufferArena.Slice,
        val capacity: Long,
        var used: Long = 0L,
    ) {
        val remaining: Long get() = capacity - used
    }

    companion object {
        const val NON_OPAQUE_ATTR_FLOATS = 19
        private const val SECTION_BLOCK_SIZE = 16
        /** Spread BLAS uploads across frames so first-load / move spikes do not spike frame time. */
        internal const val MAX_BLAS_BUILDS_PER_FRAME = 4
        internal const val TLAS_RING_SIZE = 3
        private const val MAX_BLAS_TRIANGLES_PER_FRAME = 30_000
        private const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
        /** Seven device addresses plus eight uints; must match LuminaGeometryInfo in rt_query.glsl. */
        private const val GEOMETRY_INFO_BYTES = 88L
        private const val CANONICAL_MESH_INFO_BYTES = 24L
        private const val PLACEMENT_INFO_BYTES = 16L
        /** Opaque and non-opaque are the only normal section BLAS geometries. */
        internal const val MAX_SECTION_GEOMETRIES = 2
        /** High bit marks a reference into a section fallback attribute stream. */
        internal const val FALLBACK_PRIMITIVE_REF = Int.MIN_VALUE
        private const val MAX_CANONICAL_PLACEMENT_REF = 0x8000
        internal const val CANONICAL_PRIMITIVE_MASK = 0xFFFF
        private const val CANONICAL_MESH_CHUNK_BYTES = 4L * 1024L * 1024L
        private const val UPLOAD_ARENA_BYTES = 64L * 1024L * 1024L
        private const val PERSISTENT_ARENA_CHUNK_BYTES = 64L * 1024L * 1024L
        private const val PERSISTENT_ARENA_BYTES = 512L * 1024L * 1024L
        private const val TRANSIENT_ARENA_BYTES = 96L * 1024L * 1024L
        private const val TLAS_INSTANCE_LIMIT_ENV = "LUMINA_HW_TLAS_INSTANCE_LIMIT"
        private const val TRACE_TLAS_ENV = "LUMINA_TRACE_HW_TLAS"
        private const val TRACE_AS_PHASE_ENV = "LUMINA_TRACE_HW_AS_PHASE"
    }
}

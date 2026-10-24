package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.vk.AccelerationStructure
import me.snowmii.lumina.vk.BufferRange
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.GpuUploadArena
import me.snowmii.lumina.vk.VulkanAlignments
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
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
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntList
import me.snowmii.lumina.engine.accel.ring.CircularMutationLog
import me.snowmii.lumina.engine.accel.ring.DeferredBlasReclaimer
import me.snowmii.lumina.engine.accel.ring.VersionedFrameRing
import me.snowmii.lumina.engine.accel.slot.BitSetLogicalSlotAllocator
import me.snowmii.lumina.engine.accel.slot.PersistentLogicalSceneRegistry
import java.nio.ByteBuffer
import org.slf4j.LoggerFactory
import kotlin.math.max

internal fun tlasSlotCapacity(neededInstances: Int): Int {
    require(neededInstances in 0..(1 shl 30)) { "invalid TLAS instance count" }
    val minimum = neededInstances.coerceAtLeast(64)
    return if (minimum == 64) 64 else Integer.highestOneBit(minimum - 1) shl 1
}

/** Leave most of the device-local heap for Minecraft, textures, GI and DLSS. Chunks grow lazily. */
internal fun accelerationArenaBudget(deviceLocalHeapBytes: Long): Long =
    (deviceLocalHeapBytes / 3L).coerceIn(64L * 1024L * 1024L, 8L * 1024L * 1024L * 1024L)

private fun queryAccelerationArenaBudget(physicalDevice: VkPhysicalDevice): Long =
    MemoryStack.stackPush().use { stack ->
        val memory = VkPhysicalDeviceMemoryProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memory)
        val heapBytes = (0 until memory.memoryHeapCount())
            .filter { memory.memoryHeaps(it).flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0 }
            .maxOfOrNull { memory.memoryHeaps(it).size() } ?: 0L
        accelerationArenaBudget(heapBytes)
    }

internal fun shouldCullSection(
    key: Long,
    cameraSectionX: Int,
    cameraSectionZ: Int,
    sectionRadius: Int,
    reachableSections: Set<Long>?,
): Boolean {
    val sx = SectionPos.x(key)
    val sz = SectionPos.z(key)
    if (kotlin.math.abs(sx - cameraSectionX) > sectionRadius ||
        kotlin.math.abs(sz - cameraSectionZ) > sectionRadius
    ) return true
    return reachableSections != null && key !in reachableSections
}

internal inline fun sealUploadsIfAny(uploadCount: Int, seal: () -> Unit) {
    if (uploadCount > 0) seal()
}

/**
 * Per-section BLASes + scene TLAS for sections inside [LuminaConfig.hwAccelSectionRadius].
 *
 * Ownership: once a section mesh is uploaded, the BLAS lives only on the GPU.
 * CPU mesh is discarded. Rebuild only when that section's content revision changes
 * (or the BLAS is culled for leaving the accel radius).
 */
internal class SceneAcceleration(
    private val context: VulkanContext,
    private val persistentArenaBytes: Long = queryAccelerationArenaBudget(context.requireVkPhysicalDevice()),
    private val terrainRecordBudgetNanos: Long = 750_000L,
    initialTerrainCapacity: Int = 8192,
) : AutoCloseable {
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
        org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT or
        org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT or
        KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR
    private val persistentArena = GpuBufferArena(
        device, physicalDevice, PERSISTENT_ARENA_CHUNK_BYTES, arenaUsage, true, persistentArenaBytes,
    )
    private val transientArena = GpuBufferArena(
        device, physicalDevice, TRANSIENT_ARENA_BYTES, arenaUsage, true, TRANSIENT_ARENA_BYTES,
    )
    private val freeList = TokenFreeList()
    private val transientPlanner = TransientArenaPlanner(TRANSIENT_ARENA_BYTES)
    private val completionRing = CompletionRing(TLAS_RING_SIZE)
    private val frameSlots = arrayOfNulls<FrameSlot>(TLAS_RING_SIZE)
    private val mutationLog = CircularMutationLog()
    private val slotAllocator = BitSetLogicalSlotAllocator(initialTerrainCapacity)
    private val registry = PersistentLogicalSceneRegistry(initialTerrainCapacity, slotAllocator, mutationLog)
    private val versionedRing = VersionedFrameRing(TLAS_RING_SIZE, registry, mutationLog)
    private val blasReclaimer = DeferredBlasReclaimer()
    private val dirtyCatchUpScratch = IntArrayList(256)
    private var committedFrameSlot = -1
    /** Immutable scene value; sync mutates only a successor copy. */
    private var committedScene = SceneSnapshot<CachedBlas>(emptyMap(), copy = false)
    private var committedDynamicScene = SceneSnapshot<CachedBlas>(emptyMap(), copy = false)
    private val committedDynamicInputs = HashMap<Long, SectionBuildPacket>()
    private val cachedDynamicTextures = java.util.IdentityHashMap<IntArray, GpuBufferArena.Slice>()
    private var cachedDynamicTexturesEpoch = -1L
    private val txDynamicBlas = LinkedHashMap<Long, CachedBlas>()
    private val txDynamicInputs = HashMap<Long, SectionBuildPacket>()
    private val txEmptyBuilds = ArrayList<SectionBuildPacket>()
    private val txPreparedPublicationBatches = HashSet<Long>()
    private var instanceAnchorShift: me.snowmii.lumina.engine.accel.anchor.InstanceAnchorShift? = null
    private val committedBlas: Map<Long, CachedBlas> get() = committedScene.sections
    private var committedVisibleKeys: Set<Long> = emptySet()
    private val stateBlas: Map<Long, CachedBlas> get() = requireNotNull(txBlas) { "no acceleration transaction" }
    private fun mutableStateBlas(): MutableMap<Long, CachedBlas> {
        val current = stateBlas
        if (current === committedBlas) {
            return it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap(current).also { txBlas = it }
        }
        return current as MutableMap<Long, CachedBlas>
    }
    // Prepare transaction. Committed fields above stay untouched until commitUploads.
    private var txBlas: Map<Long, CachedBlas>? = null
    private var txVisibleKeys: Set<Long>? = null
    private var txRingSlot = -1
    private var txInstanceCount = 0
    private var txGeometryTableBytes = 0L
    private var txScratch: GpuBufferArena.Slice? = null
    private var txScratchBytes = 0L
    private var txScratchPooled = false
    private var scratchPoolBytes = 0L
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
    private var cameraSectionX = Int.MIN_VALUE
    private var cameraSectionY = Int.MIN_VALUE
    private var cameraSectionZ = Int.MIN_VALUE
    private var lastQuickStamp = Long.MIN_VALUE
    private var commandPhaseSerial = 0L
    private val traceAsPhases = System.getenv(TRACE_AS_PHASE_ENV) == "1"
    private val rebuiltKeysScratch = ArrayList<SectionAccelBuild>(64)
    private val culledKeysScratch = ArrayList<Long>(64)
    private val txSupersededScratchBuffers = ArrayList<GpuBufferArena.Slice>()
    private val txTransientBuffers = ArrayList<GpuBufferArena.Slice>()
    private val txStagingBuffers = ArrayList<DeviceBuffer>()
    private val txPendingMicromaps = ArrayList<OpacityMicromap>()
    /** Dynamic texture slices cached by this transaction; their uploads die with an unsubmitted one. */
    private val txDynamicTextures = ArrayList<IntArray>()
    @Volatile
    var ready: Boolean = false
        private set
    fun tlasHandle(): Long = frameSlots.getOrNull(committedFrameSlot)?.tlasHandle ?: 0L
    fun geometryTableHandle(): Long = frameSlots.getOrNull(committedFrameSlot)?.geometryTableSlice?.handle() ?: 0L
    fun geometryTableOffset(): Long = frameSlots.getOrNull(committedFrameSlot)?.geometryTableSlice?.offset ?: 0L
    fun geometryTableSize(): Long = frameSlots.getOrNull(committedFrameSlot)?.activeGeometryTableSize ?: 0L
    internal fun dynamicGeometryTableOffset(): Long = registry.highWaterMark * SLOT_GEOMETRY_BYTES
    internal fun dynamicBlasAddress(key: Long): Long = committedDynamicScene.sections[key]?.address ?: 0L

    fun debugSnapshot(): AccelDebugSnapshot {
        val blases = ArrayList<AccelDebugBlas>(committedBlas.size)
        for (key in committedVisibleKeys) committedBlas[key]?.let { blases += it.debugBounds }
        committedDynamicScene.sections.values.forEach { blases += it.debugBounds }
        return AccelDebugSnapshot(
            ready = ready && committedFrameSlot >= 0,
            tlasInstanceCount = committedVisibleKeys.size + committedDynamicScene.sections.size,
            cameraSectionMinX = SectionPos.sectionToBlockCoord(cameraSectionX),
            cameraSectionMinY = SectionPos.sectionToBlockCoord(cameraSectionY),
            cameraSectionMinZ = SectionPos.sectionToBlockCoord(cameraSectionZ),
            blases = blases,
        )
    }
    fun beginFrame() {
        val completed = context.completedToken()
        freeList.collect(completed)
        blasReclaimer.pollReclamations(completed)
        transientPlanner.reclaim(completed)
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
        val successorScene = if (next === previousScene.sections) previousScene else previousScene.successor(
            next,
            buildSet {
                addAll(txCulled)
                for (build in txRebuilt) add(build.key)
            },
        )
        successorScene.markUsed(completionToken)
        val previousDynamicScene = committedDynamicScene
        val dynamicUnchanged = txDynamicBlas.size == previousDynamicScene.sections.size &&
            txDynamicBlas.all { (k, v) -> previousDynamicScene.sections[k] === v }
        val successorDynamicScene = if (dynamicUnchanged) {
            previousDynamicScene
        } else {
            SceneSnapshot(txDynamicBlas, copy = true)
        }
        successorDynamicScene.markUsed(completionToken)
        if (!txScratchPooled) retireBuffer(txScratch)
        for (buf in txTransientBuffers) retireBuffer(buf)
        retireStagingBuffers()
        retirePendingMicromaps()
        blasReclaimer.sealFrame(completionToken)
        for (scratch in txSupersededScratchBuffers) retireBuffer(scratch)
        committedScene = successorScene
        committedDynamicScene = successorDynamicScene
        committedDynamicInputs.clear()
        committedDynamicInputs.putAll(txDynamicInputs)
        committedVisibleKeys = requireNotNull(txVisibleKeys)
        if (successorScene !== previousScene) previousScene.release(freeList)
        if (successorDynamicScene !== previousDynamicScene) previousDynamicScene.release(freeList)
        if (txRingSlot >= 0) {
            if (txInstanceCount > 0) {
                val slot = requireNotNull(frameSlots[txRingSlot]) { "TLAS ring slot $txRingSlot missing" }
                slot.adopt(
                    successorScene.pin(),
                    successorDynamicScene.pin(),
                    completionToken,
                    txGeometryTableBytes,
                )
                committedFrameSlot = txRingSlot
            } else {
                committedFrameSlot = -1
            }
        }
        cameraSectionX = txCameraSectionX
        cameraSectionY = txCameraSectionY
        cameraSectionZ = txCameraSectionZ
        lastQuickStamp = txQuickStamp
        rebuiltKeysScratch.clear()
        rebuiltKeysScratch.addAll(txRebuilt)
        culledKeysScratch.clear()
        culledKeysScratch.addAll(txCulled)
        ready = committedFrameSlot >= 0 && (committedVisibleKeys.isNotEmpty() || hasDynamicGeometry())
        registry.commitTransaction()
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
            registry.rollbackTransaction()
            clearTx()
            versionedRing.invalidateAll()
            rebuiltKeysScratch.clear()
            culledKeysScratch.clear()
            ready = committedFrameSlot >= 0 && (committedVisibleKeys.isNotEmpty() || hasDynamicGeometry())
            lastQuickStamp = Long.MIN_VALUE
            return
        }
        uploadArena.abortPending()
        for ((key, value) in next) if (committedBlas[key] !== value) value.close()
        for ((key, blas) in txDynamicBlas) {
            if (committedDynamicScene.sections[key] !== blas) blas.close()
        }
        if (!txScratchPooled) txScratch?.close()
        for (buf in txTransientBuffers) buf.close()
        for (buf in txStagingBuffers) buf.destroy(device)
        for (micromap in txPendingMicromaps) micromap.close()
        for (words in txDynamicTextures) cachedDynamicTextures.remove(words)?.close()
        for (scratch in txSupersededScratchBuffers) scratch.destroy(device)
        registry.rollbackTransaction()
        clearTx()
        versionedRing.invalidateAll()
        rebuiltKeysScratch.clear()
        culledKeysScratch.clear()
        ready = committedFrameSlot >= 0 && (committedVisibleKeys.isNotEmpty() || hasDynamicGeometry())
        lastQuickStamp = Long.MIN_VALUE
    }

    private fun retireEnqueuedTransaction(next: Map<Long, CachedBlas>) {
        retireStagingBuffers()
        retirePendingMicromaps()
        for ((key, value) in next) if (committedBlas[key] !== value) retireBlas(value)
        committedDynamicScene.markUsed(requireNotNull(txCompletionToken))
        for ((key, blas) in txDynamicBlas) {
            if (committedDynamicScene.sections[key] !== blas) retireBlas(blas)
        }
        val token = txCompletionToken
        if (token != null) {
            blasReclaimer.sealFrame(token)
        }
        if (txRingSlot >= 0 && token != null) {
            completionRing.markUsed(txRingSlot, token)
        }
        if (!txScratchPooled) retireBuffer(txScratch)
        for (buf in txTransientBuffers) retireBuffer(buf)
        for (scratch in txSupersededScratchBuffers) retireBuffer(scratch)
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
        txDynamicBlas.clear()
        txDynamicInputs.clear()
        txEmptyBuilds.clear()
        txPreparedPublicationBatches.clear()
        txVisibleKeys = null
        txRingSlot = -1
        txInstanceCount = 0
        txGeometryTableBytes = 0L
        txScratch = null
        txScratchBytes = 0L
        txScratchPooled = false
        txQuickStamp = Long.MIN_VALUE
        txEnqueued = false
        txCompletionToken = null
        txUploadCount = 0
        txPlannedTransientBytes = 0L
        txRebuilt.clear()
        txCulled.clear()
        txSupersededScratchBuffers.clear()
        txTransientBuffers.clear()
        txStagingBuffers.clear()
        txPendingMicromaps.clear()
        txDynamicTextures.clear()
    }

    internal var terrainBuildTriangles = 0
        private set
    internal var terrainBuildNanos = 0L
        private set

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
        cmd: VkCommandBuffer,
        dynamicInputs: List<SectionBuildPacket> = emptyList(),
    ): Boolean {
        terrainBuildTriangles = 0
        terrainBuildNanos = 0L
        if (!needsSync(
            cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius,
            pendingUploads.isNotEmpty() || pendingRetires.isNotEmpty() || dynamicInputsChanged(dynamicInputs),
        )) return false

        val originChanged =
            cameraSectionX != this.cameraSectionX ||
                cameraSectionY != this.cameraSectionY ||
                cameraSectionZ != this.cameraSectionZ

        // Copy on the first terrain mutation; dynamic-only frames reuse the static scene.
        registry.beginTransaction()
        txBlas = committedBlas
        txVisibleKeys = committedVisibleKeys
        txRingSlot = -1
        txInstanceCount = 0
        txGeometryTableBytes = 0L
        txScratch = null
        txScratchBytes = 0L
        txScratchPooled = false
        txRebuilt.clear()
        txCulled.clear()

        var dirty = hasDynamicGeometry()
        for (key in pendingRetires) {
            if (key in stateBlas) {
                mutableStateBlas().remove(key)
                registry.unregister(key)
                txCulled += key
                dirty = true
            }
        }

        var maxScratch = 0L
        // Reserve a chunk for dynamic replacements and growing frame tables. Admission
        // must leave deferred terrain queued, rather than upload it and roll back on OOM.
        var persistentBytesRemaining = (persistentArenaBytes / PERSISTENT_ARENA_CHUNK_BYTES *
            PERSISTENT_ARENA_CHUNK_BYTES - persistentArena.liveBytes() -
            minOf(PERSISTENT_ARENA_CHUNK_BYTES, persistentArenaBytes / 8)).coerceAtLeast(0L)
        val pendingRebuilds = ArrayList<BlasRebuild>(minOf(pendingUploads.size, MAX_BLAS_BUILDS_PER_FRAME))
        val buildPlanner = AccelerationBuildPlanner(
            MAX_BLAS_BUILDS_PER_FRAME,
            MAX_BLAS_TRIANGLES_PER_FRAME,
            (TRANSIENT_ARENA_BYTES - transientPlanner.liveBytes()).coerceAtLeast(0L),
        )
        val maximumNewInstances = pendingUploads.size
        var plannedTerrainCapacity = registry.capacity
        while ((registry.activeCount + maximumNewInstances) * 10 >= plannedTerrainCapacity * 9 &&
            plannedTerrainCapacity < me.snowmii.lumina.engine.accel.slot.LogicalSlotAllocator.MAX_CAPACITY_CEILING
        ) {
            plannedTerrainCapacity = minOf(plannedTerrainCapacity * 3 / 2,
                me.snowmii.lumina.engine.accel.slot.LogicalSlotAllocator.MAX_CAPACITY_CEILING)
        }
        val plannedInstanceCount = max(plannedTerrainCapacity + dynamicInputs.size, 1)
        val plannedTlas = queryTlasSizing(plannedInstanceCount)
        check(buildPlanner.reserveTransient(
            budgetAligned(plannedTlas.scratchBytes, scratchAlign),
        )) { "transient frame budget cannot fit TLAS scratch" }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_PLAN).use {
            try {
                // Dynamic geometry is a complete frame replacement, with its own build/triangle budget.
                // Only the shared transient byte ceiling is charged to the terrain planner.
                var dynamicBytes = 0L
                for (input in dynamicInputs) {
                    if (input.epoch != GeometryStore.epoch() || input.prepared.triangleCount == 0) continue
                    val resident = committedDynamicScene.sections[input.key]
                    if (input.dynamicRigid && resident?.revision == input.revision) {
                        txDynamicBlas[input.key] = resident
                        txDynamicInputs[input.key] = input
                        dirty = true
                        continue
                    }
                    val bytes = input.cost.transientBytes
                    val textureWords = input.textureWords
                    val texturePersistentBytes = if (textureWords != null && input.epoch == cachedDynamicTexturesEpoch &&
                        cachedDynamicTextures.containsKey(textureWords)) 0L else (textureWords?.size ?: 0) * Int.SIZE_BYTES.toLong()
                    val persistentBytes = input.cost.metadataBytes + input.cost.accelerationStorageBytes + texturePersistentBytes
                    if (persistentBytes > persistentBytesRemaining) continue
                    if (dynamicBytes + bytes > MAX_DYNAMIC_TRANSIENT_BYTES || !buildPlanner.reserveTransient(bytes)) continue
                    persistentBytesRemaining -= persistentBytes
                    dynamicBytes += bytes
                    txDynamicInputs[input.key] = input
                    val scratchOffset = VulkanMemory.alignUp(maxScratch, scratchAlign)
                    maxScratch = scratchOffset + input.sizing.scratchBytes
                    val micromap = OpacityMicromap.create(device, OpacityMicromapData.EMPTY, ::allocPersistent)
                    txPendingMicromaps += micromap
                    pendingRebuilds += BlasRebuild(input.key, input, input.revision, input.debugBounds, scratchOffset, micromap)
                }
                val dynamicBuilds = pendingRebuilds.size
                var uploadIndex = 0
                while (uploadIndex < pendingUploads.size) {
                    if (pendingRebuilds.size - dynamicBuilds >= MAX_BLAS_BUILDS_PER_FRAME) break
                    val first = pendingUploads[uploadIndex]
                    val groupSize = if (first.publicationBatch == 0L) 1 else first.publicationBatchSize
                    val end = minOf(uploadIndex + groupSize, pendingUploads.size)
                    val group = pendingUploads.subList(uploadIndex, end)
                    uploadIndex = end
                    if (group.size != groupSize || group.any {
                            it.epoch != GeometryStore.epoch() || it.publicationBatch != first.publicationBatch
                        }) continue
                    val persistentBytes = group.sumOf { input ->
                        if (input.prepared.triangleCount == 0 || stateBlas[input.key]?.revision == input.revision) 0L
                        else input.cost.metadataBytes + input.cost.accelerationStorageBytes
                    }
                    if (persistentBytes > persistentBytesRemaining) continue
                    val rebuilds = ArrayList<BlasRebuild>(groupSize)
                    var groupCost = AccelerationBuildCost.EMPTY
                    var groupScratch = maxScratch
                    var canBuild = true
                    for (originalInput in group) {
                        if (originalInput.prepared.triangleCount == 0 ||
                            stateBlas[originalInput.key]?.revision == originalInput.revision) continue
                        val micromap = OpacityMicromap.create(device, originalInput.opacity, ::allocPersistent)
                        txPendingMicromaps += micromap
                        val sizing = if (originalInput.opacity.indices.isEmpty()) originalInput.sizing else
                            BlasSizer.querySizing(originalInput.prepared.geometryCounts, originalInput.prepared.opaqueTriCount,
                                originalInput.geometrySources, originalInput.opacity, micromap.handle)
                        val cost = if (originalInput.opacity.indices.isEmpty()) originalInput.cost else
                            BlasSizer.computeCost(originalInput.prepared, originalInput.accel.attrs.size,
                                sizing, opacity = originalInput.opacity)
                        val input = originalInput.copy(sizing = sizing, cost = cost)
                        val scratchOffset = VulkanMemory.alignUp(groupScratch, scratchAlign)
                        groupScratch = scratchOffset + sizing.scratchBytes
                        rebuilds += BlasRebuild(input.key, input, input.revision, input.debugBounds, scratchOffset, micromap)
                        if (sizing.scratchBytes > MAX_SCRATCH_BYTES) canBuild = false
                        groupCost = AccelerationBuildCost(
                            groupCost.triangles + cost.triangles,
                            groupCost.stagingBytes + cost.stagingBytes,
                            groupCost.expandedVertexBytes + cost.expandedVertexBytes,
                            groupCost.metadataBytes + cost.metadataBytes,
                            groupCost.accelerationStorageBytes + cost.accelerationStorageBytes,
                            groupCost.instanceBytes + cost.instanceBytes,
                            groupCost.scratchBytes + cost.scratchBytes,
                            groupCost.opacityMicrotriangles + cost.opacityMicrotriangles,
                        )
                    }
                    if (!canBuild || (rebuilds.isNotEmpty() && !buildPlanner.admit(groupCost, rebuilds.size))) {
                        for (rebuild in rebuilds) {
                            txPendingMicromaps.remove(rebuild.micromap)
                            rebuild.micromap.close()
                        }
                        continue
                    }
                    persistentBytesRemaining -= persistentBytes
                    maxScratch = groupScratch
                    pendingRebuilds.addAll(rebuilds)
                    for (input in group) {
                        if (input.prepared.triangleCount == 0) txEmptyBuilds += input
                    }
                    if (rebuilds.isEmpty() && first.publicationBatch != 0L) {
                        txPreparedPublicationBatches += first.publicationBatch
                    }
                }
                val instanceCount = plannedTerrainCapacity
                val willBuildTlas = pendingRebuilds.isNotEmpty() || txEmptyBuilds.isNotEmpty() || txDynamicBlas.isNotEmpty() || dirty || committedFrameSlot < 0 || originChanged
                if (willBuildTlas) {
                    var ringSlot = completionRing.acquire(context.completedToken(), committedFrameSlot)
                    var attempts = 1
                    while (ringSlot != null && frameSlots[ringSlot]?.inUse() == true && attempts < TLAS_RING_SIZE) {
                        ringSlot = completionRing.acquire(context.completedToken(), committedFrameSlot)
                        attempts++
                    }
                    if (ringSlot == null || frameSlots[ringSlot]?.inUse() == true) {
                        return false
                    }
                    ensureFrameSlot(ringSlot, instanceCount)
                    txRingSlot = ringSlot
                    maxScratch = max(maxScratch, plannedTlas.scratchBytes)
                    ensureScratch(maxScratch)
                }
            } catch (failure: Throwable) {
                throw failure
            }
        }

        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS).use {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS).use {
            if (pendingRebuilds.isNotEmpty()) {
                // Dynamic builds precede terrain. Keep their timings separate so moving
                // entities cannot reduce the chunk streaming allowance.
                val terrainStart = pendingRebuilds.indexOfFirst { !it.input.dynamic }
                    .let { if (it < 0) pendingRebuilds.size else it }
                if (terrainStart > 0) buildBlasBatched(pendingRebuilds.subList(0, terrainStart), cmd)
                if (terrainStart < pendingRebuilds.size) {
                    val start = System.nanoTime()
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TERRAIN).use {
                        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_TERRAIN).use {
                            buildBlasBatched(pendingRebuilds.subList(terrainStart, pendingRebuilds.size), cmd)
                        }
                    }
                    terrainBuildNanos = System.nanoTime() - start
                }
                dirty = true
            }
        }
        }
        for (input in txEmptyBuilds) {
            if (input.publicationBatch != 0L && input.publicationBatch !in txPreparedPublicationBatches) continue
            if (stateBlas[input.key] != null) {
                mutableStateBlas().remove(input.key)
                registry.unregister(input.key)
                txCulled += input.key
                dirty = true
            }
            txRebuilt += SectionAccelBuild(input.key, input.revision, input.epoch)
        }
        val visibleKeys = if (stateBlas === committedBlas) committedVisibleKeys else stateBlas.keys
        // Every insertion/removal above already marks the scene dirty; comparing all
        // resident keys again makes a small streaming batch cost O(scene size).
        txVisibleKeys = visibleKeys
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
        committedScene = SceneSnapshot(emptyMap(), copy = false)
        val previousDynamicScene = committedDynamicScene
        committedDynamicScene = SceneSnapshot(emptyMap(), copy = false)
        committedDynamicInputs.clear()
        for (slice in cachedDynamicTextures.values) {
            retireBuffer(slice)
        }
        cachedDynamicTextures.clear()
        cachedDynamicTexturesEpoch = -1L
        previousDynamicScene.release(freeList)
        committedVisibleKeys = emptySet()
        previousScene.release(freeList)
        for (slot in frameSlots) {
            slot?.releaseSnapshot()
        }
        committedFrameSlot = -1
        registry.clear()
        versionedRing.invalidateAll()
        rebuiltKeysScratch.clear()
        culledKeysScratch.clear()
        lastQuickStamp = Long.MIN_VALUE
        ready = false
    }

    /** Atlas/model reload: drop in-flight builds and retire GPU sources on their completion tokens. */
    fun prepareResourceReload() {
        if (txBlas != null) abandonUploads()
        freeList.collect(context.completedToken())
        invalidateAll()
        destroyRingSlots()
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
    fun hasDynamicGeometry(): Boolean = committedDynamicScene.sections.isNotEmpty()
    internal fun dynamicInputsChanged(inputs: List<SectionBuildPacket>): Boolean {
        if (inputs.size != committedDynamicInputs.size) return true
        for (input in inputs) {
            val previous = committedDynamicInputs[input.key] ?: return true
            if (!input.dynamicRigid || input.epoch != previous.epoch || input.revision != previous.revision ||
                input.sectionX != previous.sectionX || input.sectionY != previous.sectionY ||
                input.sectionZ != previous.sectionZ || !input.dynamicTransform.contentEquals(previous.dynamicTransform)
            ) return true
        }
        return false
    }
    fun isResidentUpToDate(key: Long, revision: Int): Boolean = committedBlas[key]?.revision == revision

    fun availableTransientBytes(): Long {
        val plannedInstanceCount = max(committedBlas.size + MAX_BLAS_BUILDS_PER_FRAME +
            me.snowmii.lumina.engine.geometry.DynamicGeometryCapture.MAX_BATCHES, 1)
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
    ): Boolean {
        if (hasPendingUploads) return true
        // The scheduler already resolves reachability into bounded retire packets.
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
        val totalActive = registry.activeCount + txDynamicBlas.size
        if (totalActive == 0) {
            txInstanceCount = 0
            slot.tablesValid = false
            return
        }

        val ringSlot = slot.index
        val originChanged = slot.originX != cameraSectionX ||
            slot.originY != cameraSectionY ||
            slot.originZ != cameraSectionZ

        val isPartial = versionedRing.determineCatchUpSlots(ringSlot, dirtyCatchUpScratch)
        // Growth moves the dynamic suffix even when the physical FIF buffer still fits.
        // Clear its old descriptors before a larger TLAS can treat them as terrain.
        val needFullSync = !isPartial || !slot.tablesValid ||
            registry.capacity != slot.initializedTerrainDescriptors
        slot.tablesValid = false
        // Dynamic instances follow the terrain high-water mark. Slots it grew over may still hold this
        // slot's previous dynamic descriptors, so they are rewritten (or zeroed) before any anchor shift.
        if (!needFullSync) for (s in slot.previousHighWaterMark until registry.highWaterMark) dirtyCatchUpScratch.add(s)
        dirtyCatchUpScratch.sort(null)

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TABLES).use {
            LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
                if (needFullSync) {
                    updateGeometryTableForSlots(cmd, slot, dirtyCatchUpScratch, isFullSync = true)
                } else if (dirtyCatchUpScratch.isNotEmpty() || txDynamicBlas.isNotEmpty()) {
                    updateGeometryTableForSlots(cmd, slot, dirtyCatchUpScratch, isFullSync = false)
                }
            }
        }
        txGeometryTableBytes = (registry.highWaterMark + txDynamicBlas.size) * SLOT_GEOMETRY_BYTES

        val originX = SectionPos.sectionToBlockCoord(cameraSectionX)
        val originY = SectionPos.sectionToBlockCoord(cameraSectionY)
        val originZ = SectionPos.sectionToBlockCoord(cameraSectionZ)

        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
            if (originChanged && !needFullSync) {
                val shift = instanceAnchorShift ?: me.snowmii.lumina.engine.accel.anchor.InstanceAnchorShift(context)
                    .also { instanceAnchorShift = it }
                val shiftCount = registry.highWaterMark
                if (shiftCount > 0) {
                    shift.record(cmd, slot.instancesSlice.deviceAddress(device), shiftCount,
                        (slot.originX - cameraSectionX) * 16f,
                        (slot.originY - cameraSectionY) * 16f,
                        (slot.originZ - cameraSectionZ) * 16f)
                }
            }
            if (needFullSync) {
                val targetCount = registry.capacity
                val bytes = targetCount * 64L
                if (bytes > 0L) {
                    uploadInto(cmd, slot.instancesSlice, 0L, bytes) { host ->
                        var addr = MemoryUtil.memAddress(host)
                        for (s in 0 until registry.highWaterMark) {
                            val blas = registry.getBlas(s)
                            writeInstanceDescriptor(addr, s, blas, originX, originY, originZ)
                            addr += 64
                        }
                        for (s in registry.highWaterMark until targetCount) {
                            MemoryUtil.memSet(addr, 0, 64)
                            addr += 64
                        }
                        host.position(bytes.toInt())
                    }
                }
            } else if (dirtyCatchUpScratch.isNotEmpty()) {
                forEachDirtyRun(dirtyCatchUpScratch) { first, end ->
                    val bytes = (end - first) * 64L
                    uploadInto(cmd, slot.instancesSlice, first * 64L, bytes) { host ->
                        var addr = MemoryUtil.memAddress(host)
                        for (s in first until end) {
                            writeInstanceDescriptor(addr, s, registry.getBlas(s), originX, originY, originZ)
                            addr += 64
                        }
                        host.position(bytes.toInt())
                    }
                }
            }

            if (txDynamicBlas.isNotEmpty()) {
                val dynBytes = txDynamicBlas.size * 64L
                val dynOffset = registry.highWaterMark * 64L
                uploadInto(cmd, slot.instancesSlice, dynOffset, dynBytes) { host ->
                    var addr = MemoryUtil.memAddress(host)
                    var d = 0
                    for ((key, dynBlas) in txDynamicBlas) {
                        val slotId = registry.highWaterMark + d
                        writeInstanceDescriptor(addr, slotId, dynBlas, originX, originY, originZ)
                        txDynamicInputs[key]?.let { input ->
                            input.dynamicTransform?.let { transform ->
                                for (i in 0 until 12) MemoryUtil.memPutFloat(addr + i * 4L, transform[i])
                                MemoryUtil.memPutFloat(addr + 12, transform[3] + (input.sectionX - cameraSectionX) * 16f)
                                MemoryUtil.memPutFloat(addr + 28, transform[7] + (input.sectionY - cameraSectionY) * 16f)
                                MemoryUtil.memPutFloat(addr + 44, transform[11] + (input.sectionZ - cameraSectionZ) * 16f)
                            }
                            // Particles never block light and the first-person body only blocks it; see the mask constants.
                            val mask = when {
                                input.particle -> PARTICLE_INSTANCE_MASK
                                input.shadowOnly -> SHADOW_ONLY_INSTANCE_MASK
                                else -> 0
                            }
                            if (mask != 0) MemoryUtil.memPutInt(addr + 48,
                                (mask shl 24) or (MemoryUtil.memGetInt(addr + 48) and 0x00FFFFFF))
                        }
                        addr += 64
                        d++
                    }
                    host.position(dynBytes.toInt())
                }
            }
            GpuBarriers.afterTransfer(cmd)
        }

        var activePrimitiveCount = registry.highWaterMark + txDynamicBlas.size
        val instanceLimit = System.getenv(TLAS_INSTANCE_LIMIT_ENV)?.toIntOrNull()
        if (instanceLimit != null && instanceLimit in 0 until activePrimitiveCount) {
            activePrimitiveCount = instanceLimit
        }

        if (activePrimitiveCount > 0) {
            LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_TLAS).use {
                MemoryStack.stackPush().use { stack ->
                    val geom = VkAccelerationStructureGeometryKHR.calloc(1, stack)
                    geom[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                    geom[0].geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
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

                    ensureScratch(queryTlasSizing(activePrimitiveCount).scratchBytes)
                    info[0].dstAccelerationStructure(slot.tlasHandle)
                    info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress()))
                    val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                    range[0].primitiveCount(activePrimitiveCount).primitiveOffset(0).firstVertex(0).transformOffset(0)

                    traceCommandPhase("TLAS_BUILD") {
                        "instances=$activePrimitiveCount tlas=${slot.tlasHandle} " +
                            "scratch=${scratchAddress()} scratchBytes=$txScratchBytes"
                    }
                    KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, stack.pointers(range.address()))
                    GpuBarriers.afterAccelerationStructureBuild(cmd)
                }
            }
        }

        versionedRing.markSynced(ringSlot, registry.globalMutationRevision)
        slot.originX = cameraSectionX
        slot.originY = cameraSectionY
        slot.originZ = cameraSectionZ
        slot.initializedTerrainDescriptors = registry.capacity
        slot.previousHighWaterMark = registry.highWaterMark
        txInstanceCount = totalActive
    }

    private inner class PreparedBlasBuild(
        val rebuild: BlasRebuild,
        var fallbackAttrs: GpuBufferArena.Slice?,
        var positionsDevice: GpuBufferArena.Slice?,
        var textureDevice: GpuBufferArena.Slice?,
        var accelerationStorage: GpuBufferArena.Slice?,
        var acceleration: AccelerationStructure?,
        val tableRecords: List<GeometryTableRecord>,
        val positionAddress: Long,
        var opacityIndexAddress: Long = 0L,
    ) {
        fun release(device: VkDevice, txTransientBuffers: MutableList<GpuBufferArena.Slice>) {
            acceleration?.destroy()
            accelerationStorage?.close()
            fallbackAttrs?.close()
            positionsDevice?.let {
                txTransientBuffers.remove(it)
                it.close()
            }
            if (!rebuild.input.dynamic) {
                textureDevice?.close()
            }
        }

        fun toCachedBlas(): CachedBlas {
            val flattened = rebuild.input.prepared
            val cached = CachedBlas(
                requireNotNull(acceleration),
                requireNotNull(accelerationStorage),
                rebuild.revision,
                fallbackAttrs,
                tableRecords,
                flattened.opaqueTriCount,
                flattened.geometryCounts.sum(),
                flattened.geometryCounts.size,
                rebuild.debugBounds,
                rebuild.micromap,
                if (rebuild.input.dynamic) null else textureDevice,
                rebuild.input.accel.mayContainGlass(),
            )
            acceleration = null
            accelerationStorage = null
            fallbackAttrs = null
            positionsDevice = null
            textureDevice = null
            return cached
        }
    }

    private fun prepareBlasBuild(
        rebuild: BlasRebuild,
        cmd: VkCommandBuffer,
    ): PreparedBlasBuild {
        val input = rebuild.input
        check(GeometryStore.epoch() == input.epoch) { "geometry epoch changed before building section ${input.key}" }
        var fallbackAttrs: GpuBufferArena.Slice? = null
        var positionsDevice: GpuBufferArena.Slice? = null
        var accelerationStorage: GpuBufferArena.Slice? = null
        var acceleration: AccelerationStructure? = null
        var textureDevice: GpuBufferArena.Slice? = null
        try {
            input.textureWords?.let { textureDevice = resolveDynamicTextureSlice(cmd, it, input.epoch) }
            val flattened = input.prepared
            traceCommandPhase("BLAS_UPLOAD") {
                "section=${input.key} revision=${rebuild.revision} triangles=${flattened.triangleCount} " +
                    "geometries=${flattened.geometryCounts.contentToString()}"
            }
            val mediumCells = input.accel.mediumCells
            if (input.accel.triangleCount > 0) {
                fallbackAttrs = uploadTriangleRecords(cmd, input.accel.attrs, mediumCells)
            }
            positionsDevice = uploadTransientFloatArray(
                cmd,
                flattened.vertices,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                    VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
                    KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
            )
            txTransientBuffers += positionsDevice
            val fallbackAddress = fallbackAttrs?.deviceAddress(device) ?: 0L
            val mediumCellsAddress = if (mediumCells == null || fallbackAddress == 0L) 0L
                else fallbackAddress + input.accel.attrs.size * Int.SIZE_BYTES.toLong()
            accelerationStorage = persistentArena.allocate(
                input.sizing.storageBytes,
                alignments.accelerationStructureStorage(),
            )
            // The arena already aligned the range; the physical-device overload creates throwaway buffers to re-check it.
            acceleration = AccelerationStructure.createOnRange(
                device,
                accelerationStorage.range,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
            )
            val positionAddress = requireNotNull(positionsDevice).deviceAddress(device)
            val geometryCount = flattened.geometryCounts.size
            val tableRecords = ArrayList<GeometryTableRecord>(geometryCount)
            var refBase = 0
            for (i in flattened.geometryCounts.indices) {
                val count = flattened.geometryCounts[i]
                val flags = (if (textureDevice != null) GEOMETRY_FLAG_CUSTOM_TEXTURE else 0) or
                    (if (input.dynamic) GEOMETRY_FLAG_DYNAMIC else 0) or
                    (if (input.dynamicTransform != null) 8 else 0) or
                    (if (input.particle) GEOMETRY_FLAG_PARTICLE else 0) or
                    GEOMETRY_FLAG_DIRECT
                val source = input.geometrySources.getOrNull(i)
                tableRecords += GeometryTableRecord(
                    0L, // Retired canonical indirection; preserve the 80-byte table ABI.
                    0L,
                    fallbackAddress,
                    0L, // Reserved former canonical shading pointer.
                    mediumCellsAddress,
                    refBase,
                    count,
                    flags,
                    rebuild.revision,
                    source?.let { SectionPos.x(it.sectionKey) } ?: input.sectionX,
                    source?.let { SectionPos.y(it.sectionKey) } ?: input.sectionY,
                    source?.let { SectionPos.z(it.sectionKey) } ?: input.sectionZ,
                    textureDevice?.deviceAddress(device) ?: 0L,
                    directLightCount = 0,
                )
                refBase += count
            }
            return PreparedBlasBuild(
                rebuild,
                fallbackAttrs,
                positionsDevice,
                textureDevice,
                accelerationStorage,
                acceleration,
                tableRecords,
                positionAddress,
                opacityIndexAddress = 0L,
            )
        } catch (t: Throwable) {
            acceleration?.destroy()
            accelerationStorage?.close()
            fallbackAttrs?.close()
            positionsDevice?.let {
                txTransientBuffers.remove(it)
                it.close()
            }
            if (!rebuild.input.dynamic) {
                textureDevice?.close()
            }
            throw t
        }
    }

    private fun buildBlasBatched(
        pendingRebuilds: List<BlasRebuild>,
        cmd: VkCommandBuffer,
    ) {
        val preparedBuilds = ArrayList<PreparedBlasBuild>(pendingRebuilds.size)
        var terrainBuilds = 0
        var terrainStart = 0L
        var previousPublicationBatch = 0L
        try {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_UPLOAD).use {
                LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_UPLOAD).use {
                    for (rebuild in pendingRebuilds) {
                        if (!rebuild.input.dynamic) {
                            // Larger batches drain cheap terrain quickly without forcing
                            // every selected upload into this frame. Deferred packets remain
                            // queued: only prepared builds enter txRebuilt and get acknowledged.
                            val samePublicationBatch = rebuild.input.publicationBatch != 0L &&
                                rebuild.input.publicationBatch == previousPublicationBatch
                            if (!samePublicationBatch && terrainBuilds > 0 &&
                                System.nanoTime() - terrainStart >= terrainRecordBudgetNanos) break
                            if (terrainBuilds == 0) terrainStart = System.nanoTime()
                            terrainBuilds++
                            previousPublicationBatch = rebuild.input.publicationBatch
                        }
                        preparedBuilds += prepareBlasBuild(rebuild, cmd)
                        if (rebuild.input.publicationBatch != 0L) {
                            txPreparedPublicationBatches += rebuild.input.publicationBatch
                        }
                    }
                }
            }
            val hasOpacity = preparedBuilds.any {
                it.rebuild.input.opacity.indices.isNotEmpty()
            }
            if (hasOpacity) {
                val opacityScope = if (LuminaFrameProfiler.isCapturing())
                    LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_OPACITY) else null
                opacityScope.use {
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_OPACITY_RECORD).use {
                        for (prep in preparedBuilds) {
                            val input = prep.rebuild.input
                            if (input.opacity.indices.isNotEmpty()) {
                                val buildScratchAddress = scratchAddress(prep.rebuild.scratchOffset)
                                prep.opacityIndexAddress = prep.rebuild.micromap.record(cmd, input.opacity, buildScratchAddress) { size, fill ->
                                    val buffer = allocTransient(size, 256L)
                                    txTransientBuffers += buffer
                                    uploadInto(cmd, buffer, 0L, size, fill)
                                    buffer
                                }
                            }
                        }
                    }
                }
            }
            LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_BARRIER).use {
                GpuBarriers.afterTransfer(cmd)
            }

            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS_BUILD_CPU).use {
                // One build call per chunk: every build's structs live on the thread's 64 KiB LWJGL
                // stack, which hundreds of dynamic objects in one frame overflowed.
                for (chunkStart in preparedBuilds.indices step BLAS_BUILDS_PER_CALL)
                MemoryStack.stackPush().use { stack ->
                    val count = minOf(BLAS_BUILDS_PER_CALL, preparedBuilds.size - chunkStart)
                    val pInfos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(count, stack)
                    val ppBuildRangeInfos = stack.mallocPointer(count)

                    for (b in 0 until count) {
                        val prep = preparedBuilds[chunkStart + b]
                        val input = prep.rebuild.input
                        val flattened = input.prepared
                        val geometryCount = flattened.geometryCounts.size

                        val geom = VkAccelerationStructureGeometryKHR.calloc(geometryCount, stack)
                        val ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(geometryCount, stack)

                        var vertexBase = 0
                        var refBase = 0
                        for (i in 0 until geometryCount) {
                            val opaque = input.geometryIsOpaque(i)
                            val triCount = flattened.geometryCounts[i]
                            fillTriangleGeom(
                                stack,
                                geom[i],
                                prep.positionAddress + vertexBase * 12L,
                                triCount * 3 - 1,
                                opaque,
                            )
                            attachOpacityMicromap(
                                stack,
                                geom[i].geometry().triangles(),
                                input.opacity,
                                i,
                                prep.rebuild.micromap.handle,
                                prep.opacityIndexAddress + refBase * 4L,
                            )
                            ranges[i].primitiveCount(triCount).primitiveOffset(0).firstVertex(0).transformOffset(0)
                            vertexBase += triCount * 3
                            refBase += triCount
                        }

                        pInfos[b].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                            .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                            .flags(if (input.dynamic) KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR
                                   else KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                            .mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                            .geometryCount(geometryCount)
                            .pGeometries(geom)
                            .dstAccelerationStructure(prep.acceleration!!.handle())
                            .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress(prep.rebuild.scratchOffset)))

                        ppBuildRangeInfos.put(b, ranges.address())

                        traceCommandPhase("BLAS_BUILD") {
                            "section=${input.key} revision=${prep.rebuild.revision} blas=${prep.acceleration!!.handle()} " +
                                "address=${prep.acceleration!!.deviceAddress()} geometries=${flattened.geometryCounts.contentToString()} " +
                                "scratch=${scratchAddress(prep.rebuild.scratchOffset)} scratchBytes=$txScratchBytes"
                        }
                    }

                    val buildScope = if (LuminaFrameProfiler.isCapturing())
                        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_BUILD) else null
                    buildScope.use {
                        KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, pInfos, ppBuildRangeInfos)
                    }
                }
            }

            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS_REGISTER).use {
                for (prep in preparedBuilds) {
                    val built = prep.toCachedBlas()
                    txPendingMicromaps.remove(prep.rebuild.micromap)
                    if (prep.rebuild.input.dynamic) {
                        txDynamicBlas[prep.rebuild.key] = built
                    } else {
                        mutableStateBlas()[prep.rebuild.key] = built
                        registry.register(prep.rebuild.key, built)
                        txRebuilt += SectionAccelBuild(prep.rebuild.key, prep.rebuild.revision, prep.rebuild.input.epoch)
                        terrainBuildTriangles += prep.rebuild.input.prepared.triangleCount
                    }
                }
            }
        } finally {
            for (prep in preparedBuilds) {
                prep.release(device, txTransientBuffers)
            }
        }
    }

    private fun budgetAligned(size: Long, alignment: Long): Long =
        if (size == 0L) 0L else VulkanMemory.alignUp(max(size, Int.SIZE_BYTES.toLong()), alignment)

    // Build flags and device are fixed for this owner. Bound cached counts across camera travel.
    private val tlasSizingCache = object : LinkedHashMap<Int, BlasSizing>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, BlasSizing>): Boolean =
            size > TLAS_SIZING_CACHE_ENTRIES
    }

    private fun queryTlasSizing(instanceCount: Int): BlasSizing = tlasSizingCache.getOrPut(instanceCount) {
        MemoryStack.stackPush().use { stack ->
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




    private fun uploadTransientFloatArray(
        cmd: VkCommandBuffer,
        data: FloatArray,
        @Suppress("UNUSED_PARAMETER") usage: Int,
    ): GpuBufferArena.Slice {
        val size = (data.size * Float.SIZE_BYTES).coerceAtLeast(Float.SIZE_BYTES).toLong()
        val slice = allocTransient(size, alignments.bufferDeviceAddress())
        uploadInto(cmd, slice, 0L, size) { dst ->
            dst.asFloatBuffer().put(data)
            dst.position(data.size * Float.SIZE_BYTES)
        }
        return slice
    }

    private fun uploadIntArray(cmd: VkCommandBuffer, data: IntArray, usage: Int): GpuBufferArena.Slice =
        uploadToDevice(cmd, (data.size * Int.SIZE_BYTES).coerceAtLeast(Int.SIZE_BYTES).toLong(), usage) { dst ->
            dst.asIntBuffer().put(data)
            dst.position(data.size * Int.SIZE_BYTES)
        }

    private fun resolveDynamicTextureSlice(cmd: VkCommandBuffer, words: IntArray, epoch: Long): GpuBufferArena.Slice {
        if (epoch != cachedDynamicTexturesEpoch) {
            for (slice in cachedDynamicTextures.values) {
                retireBuffer(slice)
            }
            cachedDynamicTextures.clear()
            cachedDynamicTexturesEpoch = epoch
        }
        val existing = cachedDynamicTextures[words]
        if (existing != null) return existing
        val slice = uploadIntArray(cmd, words, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
        cachedDynamicTextures[words] = slice
        txDynamicTextures += words
        return slice
    }

    /** Packed [TriangleRecord] stream; the shader loads it as 16-byte aligned uvec4s. */
    /** Medium cells follow the records in the same slice, written straight into the staging ring. */
    private fun uploadTriangleRecords(cmd: VkCommandBuffer, records: IntArray, mediumCells: IntArray?): GpuBufferArena.Slice {
        val words = records.size + (mediumCells?.size ?: 0)
        val size = (words * Int.SIZE_BYTES).coerceAtLeast(TriangleRecord.BYTES).toLong()
        val slice = persistentArena.allocate(size, recordAlignment())
        uploadInto(cmd, slice, 0L, size) { dst ->
            dst.asIntBuffer().put(records).apply { mediumCells?.let(::put) }
            dst.position(words * Int.SIZE_BYTES)
        }
        return slice
    }

    private fun recordAlignment(): Long = max(alignments.bufferDeviceAddress(), TriangleRecord.DEVICE_ALIGNMENT)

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
        val slot = requireNotNull(frameSlots.getOrNull(txRingSlot)) { "scratch needs an acquired FIF slot" }
        if (slot.scratchCapacity >= neededWithAlign) {
            txScratch = slot.scratchSlice
            txScratchBytes = slot.scratchCapacity
            txScratchPooled = true
            return
        }
        val grown = max(neededWithAlign, max(txScratchBytes, 256L * 1024L))
        txScratchBytes = grown.coerceAtMost(MAX_SCRATCH_BYTES)
        val previousTxScratch = txScratch
        // Retain at most 32 MiB across the FIF ring. Oversized exceptional terrain
        // builds still use the budgeted transient arena and retire on their token.
        val canPool = slot.scratchSlice == null && scratchPoolBytes + txScratchBytes <= MAX_DYNAMIC_TRANSIENT_BYTES
        val replacement = if (canPool) allocPersistent(txScratchBytes, scratchAlign)
            else allocTransient(txScratchBytes, scratchAlign)
        txScratch = replacement
        txScratchPooled = canPool
        if (canPool) {
            slot.scratchSlice = replacement
            slot.scratchCapacity = txScratchBytes
            scratchPoolBytes += txScratchBytes
        }
        if (previousTxScratch != null) {
            // Earlier commands in this transaction may still reference this scratch
            // allocation. Keep it alive until the transaction's submission completes.
            if (previousTxScratch !== slot.scratchSlice) txSupersededScratchBuffers += previousTxScratch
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

    private inline fun traceCommandPhase(phase: String, details: () -> String) {
        if (!traceAsPhases) return
        commandPhaseSerial++
        logger.warn("[DEBUG-AS-PHASE] serial={} phase={} {}", commandPhaseSerial, phase, details())
    }

    private fun allocPersistent(size: Long, alignment: Long): GpuBufferArena.Slice =
        persistentArena.allocate(size, alignment)

    /** Called only for an unpinned, GPU-complete slot, never the committed scene's slot. */
    private fun ensureFrameSlot(index: Int, neededInstances: Int) {
        val current = frameSlots[index]
        val targetCapacity = tlasSlotCapacity(neededInstances)
        if (current != null && current.capacity >= targetCapacity) return
        val replacement = allocateFrameSlot(index, targetCapacity)
        frameSlots[index] = replacement
        if (current != null) {
            versionedRing.invalidateRingSlot(index)
            freeList.retire(retirementToken(), current::close)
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
    }

    private fun allocateFrameSlot(index: Int, capacity: Int): FrameSlot {
        val totalCapacity = capacity + me.snowmii.lumina.engine.geometry.DynamicGeometryCapture.MAX_BATCHES
        val tlasSizing = queryTlasSizing(totalCapacity)
        val storage = allocPersistent(
            tlasSizing.storageBytes,
            alignments.accelerationStructureStorage(),
        )
        val tlas = try {
            AccelerationStructure.createOnRange(
                device,
                storage.range,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
            )
        } catch (failure: Throwable) {
            storage.close()
            throw failure
        }
        var instancesBuf: GpuBufferArena.Slice? = null
        var geometryTableBuf: GpuBufferArena.Slice? = null
        try {
            instancesBuf = allocPersistent(
                budgetAligned(totalCapacity * 64L, alignments.instanceData()),
                alignments.instanceData(),
            )
            geometryTableBuf = allocPersistent(
                budgetAligned(totalCapacity * SLOT_GEOMETRY_BYTES, alignments.bufferDeviceAddress()),
                alignments.bufferDeviceAddress(),
            )
            return FrameSlot(
                index = index,
                storage = storage,
                tlasAs = tlas,
                instancesBuf = instancesBuf,
                geometryTableBuf = geometryTableBuf,
                capacity = capacity,
            )
        } catch (failure: Throwable) {
            geometryTableBuf?.close()
            instancesBuf?.close()
            tlas.destroy()
            storage.close()
            throw failure
        }
    }

    private fun writeGeometryRecordToAddr(addr: Long, record: GeometryTableRecord) {
        MemoryUtil.memPutLong(addr, record.resolvedRecordsAddress)
        MemoryUtil.memPutLong(addr + 8, record.resolvedShadingAddress)
        MemoryUtil.memPutLong(addr + 16, record.fallbackAttrsAddress)
        MemoryUtil.memPutLong(addr + 24, record.shadingAddress)
        MemoryUtil.memPutLong(addr + 32, record.mediumCellsAddress)
        MemoryUtil.memPutLong(addr + 40, record.textureAddress)

        MemoryUtil.memPutInt(addr + 48, record.primitiveRefBase)
        MemoryUtil.memPutInt(addr + 52, record.primitiveCount)
        MemoryUtil.memPutInt(addr + 56, record.flags)
        MemoryUtil.memPutInt(addr + 60, record.revision)
        MemoryUtil.memPutInt(addr + 64, record.sectionX)
        MemoryUtil.memPutInt(addr + 68, record.sectionY)
        MemoryUtil.memPutInt(addr + 72, record.sectionZ)
        MemoryUtil.memPutInt(addr + 76, record.directLightCount)
    }

    private fun writeInstanceDescriptor(
        addr: Long,
        slotId: Int,
        blas: CachedBlas?,
        originX: Int,
        originY: Int,
        originZ: Int,
    ) {
        if (blas != null) {
            val tx = (blas.debugBounds.minBlockX - originX).toFloat()
            val ty = (blas.debugBounds.minBlockY - originY).toFloat()
            val tz = (blas.debugBounds.minBlockZ - originZ).toFloat()

            MemoryUtil.memPutFloat(addr, 1f)
            MemoryUtil.memPutFloat(addr + 4, 0f)
            MemoryUtil.memPutFloat(addr + 8, 0f)
            MemoryUtil.memPutFloat(addr + 12, tx)
            MemoryUtil.memPutFloat(addr + 16, 0f)
            MemoryUtil.memPutFloat(addr + 20, 1f)
            MemoryUtil.memPutFloat(addr + 24, 0f)
            MemoryUtil.memPutFloat(addr + 28, ty)
            MemoryUtil.memPutFloat(addr + 32, 0f)
            MemoryUtil.memPutFloat(addr + 36, 0f)
            MemoryUtil.memPutFloat(addr + 40, 1f)
            MemoryUtil.memPutFloat(addr + 44, tz)

            val customIndex = slotId * GEOMETRIES_PER_SLOT
            val mask = if (blas.glass) TERRAIN_INSTANCE_MASK or GLASS_INSTANCE_MASK else TERRAIN_INSTANCE_MASK
            MemoryUtil.memPutInt(addr + 48, (mask shl 24) or (customIndex and 0x00FFFFFF))
            MemoryUtil.memPutInt(addr + 52, KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR shl 24)
            MemoryUtil.memPutLong(addr + 56, blas.address)
        } else {
            MemoryUtil.memSet(addr, 0, 64)
        }
    }

    private fun updateGeometryTableForSlots(
        cmd: VkCommandBuffer,
        slot: FrameSlot,
        dirtySlots: IntList,
        isFullSync: Boolean,
    ) {
        if (isFullSync) {
            // Initialize the entire descriptor prefix before the dynamic suffix, including unused slots.
            val totalSlots = registry.capacity
            val bytes = totalSlots * SLOT_GEOMETRY_BYTES
            if (bytes > 0L) {
                uploadInto(cmd, slot.geometryTableSlice, 0L, bytes) { host ->
                    var addr = MemoryUtil.memAddress(host)
                    for (s in 0 until totalSlots) {
                        val blas = registry.getBlas(s)
                        if (blas != null) {
                            val records = blas.tableRecords
                            for (r in 0 until minOf(records.size, GEOMETRIES_PER_SLOT)) {
                                writeGeometryRecordToAddr(addr + r * GEOMETRY_INFO_BYTES, records[r])
                            }
                            if (records.size < GEOMETRIES_PER_SLOT) {
                                MemoryUtil.memSet(addr + GEOMETRY_INFO_BYTES, 0, GEOMETRY_INFO_BYTES)
                            }
                        } else {
                            MemoryUtil.memSet(addr, 0, SLOT_GEOMETRY_BYTES)
                        }
                        addr += SLOT_GEOMETRY_BYTES
                    }
                    host.position(bytes.toInt())
                }
            }
        } else {
            forEachDirtyRun(dirtySlots) { first, end ->
                val bytes = (end - first) * SLOT_GEOMETRY_BYTES
                uploadInto(cmd, slot.geometryTableSlice, first * SLOT_GEOMETRY_BYTES, bytes) { host ->
                    var addr = MemoryUtil.memAddress(host)
                    for (s in first until end) {
                        val blas = registry.getBlas(s)
                        if (blas != null) {
                            val records = blas.tableRecords
                            for (r in 0 until minOf(records.size, GEOMETRIES_PER_SLOT)) {
                                writeGeometryRecordToAddr(addr + r * GEOMETRY_INFO_BYTES, records[r])
                            }
                            if (records.size < GEOMETRIES_PER_SLOT) {
                                MemoryUtil.memSet(addr + GEOMETRY_INFO_BYTES, 0, GEOMETRY_INFO_BYTES)
                            }
                        } else {
                            MemoryUtil.memSet(addr, 0, SLOT_GEOMETRY_BYTES)
                        }
                        addr += SLOT_GEOMETRY_BYTES
                    }
                    host.position(bytes.toInt())
                }
            }
        }

        if (txDynamicBlas.isNotEmpty()) {
            val dynBytes = txDynamicBlas.size * SLOT_GEOMETRY_BYTES
            val dynOffset = registry.highWaterMark * SLOT_GEOMETRY_BYTES
            uploadInto(cmd, slot.geometryTableSlice, dynOffset, dynBytes) { host ->
                var addr = MemoryUtil.memAddress(host)
                for ((_, dynBlas) in txDynamicBlas) {
                    val records = dynBlas.tableRecords
                    for (r in 0 until minOf(records.size, GEOMETRIES_PER_SLOT)) {
                        writeGeometryRecordToAddr(addr + r * GEOMETRY_INFO_BYTES, records[r])
                    }
                    if (records.size < GEOMETRIES_PER_SLOT) {
                        MemoryUtil.memSet(addr + GEOMETRY_INFO_BYTES, 0, GEOMETRY_INFO_BYTES)
                    }
                    addr += SLOT_GEOMETRY_BYTES
                }
                host.position(dynBytes.toInt())
            }
            txGeometryTableBytes = dynOffset + dynBytes
        } else {
            txGeometryTableBytes = registry.highWaterMark * SLOT_GEOMETRY_BYTES
        }
    }

    /** Sorted dirty slots below capacity as contiguous [first, end) runs, one staging copy each. */
    private inline fun forEachDirtyRun(sortedSlots: IntList, run: (first: Int, end: Int) -> Unit) {
        var i = 0
        while (i < sortedSlots.size) {
            val first = sortedSlots.getInt(i)
            var end = first + 1
            i++
            while (i < sortedSlots.size && sortedSlots.getInt(i) <= end) {
                end = maxOf(end, sortedSlots.getInt(i) + 1)
                i++
            }
            val lo = maxOf(first, 0)
            val hi = minOf(end, registry.capacity)
            if (lo < hi) run(lo, hi)
        }
    }

    private fun retirementToken(): GpuCompletionToken = txCompletionToken ?: context.lastSubmittedToken()

    private fun retireStagingBuffers() {
        for (buffer in txStagingBuffers) {
            freeList.retire(retirementToken()) { buffer.destroy(device) }
        }
    }

    private fun retirePendingMicromaps() {
        for (micromap in txPendingMicromaps) {
            blasReclaimer.defer(micromap)
        }
    }

    private fun retireBlas(blas: CachedBlas) {
        blasReclaimer.defer(blas)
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
        committedScene = SceneSnapshot(emptyMap(), copy = false)
        previousScene.release(freeList)
        val previousDynamicScene = committedDynamicScene
        committedDynamicScene = SceneSnapshot(emptyMap(), copy = false)
        committedDynamicInputs.clear()
        for (slice in cachedDynamicTextures.values) {
            slice.close()
        }
        cachedDynamicTextures.clear()
        cachedDynamicTexturesEpoch = -1
        previousDynamicScene.release(freeList)
        freeList.collect(context.completedToken())
        for (i in 0..<TLAS_RING_SIZE) {
            val slot = frameSlots[i]
            frameSlots[i] = null
            slot?.close()
        }
        committedFrameSlot = -1
        freeList.collect(context.completedToken())
        blasReclaimer.close()
        instanceAnchorShift?.close()
        instanceAnchorShift = null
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
        val tableRecords: List<GeometryTableRecord>,
        val opaqueTriCount: Int,
        val triangleCount: Int,
        val geometryCount: Int,
        val debugBounds: AccelDebugBlas,
        private val micromap: OpacityMicromap,
        private val texture: GpuBufferArena.Slice? = null,
        val glass: Boolean = true,
    ) : SnapshotResource(context.lastSubmittedToken()), AutoCloseable {
        val sourceSections: Set<Long> = debugBounds.sourceSections.ifEmpty {
            setOf(SectionPos.asLong(SectionPos.blockToSectionCoord(debugBounds.minBlockX),
                SectionPos.blockToSectionCoord(debugBounds.minBlockY), SectionPos.blockToSectionCoord(debugBounds.minBlockZ)))
        }
        private var acceleration: AccelerationStructure? = acceleration
        private var storage: GpuBufferArena.Slice? = storage
        val handle: Long get() = requireNotNull(acceleration).handle()
        val address: Long = requireNotNull(acceleration).deviceAddress()

        override fun destroyResource() = close()

        override fun close() {
            val ownedAcceleration = acceleration ?: return
            acceleration = null
            ownedAcceleration.destroy()
            micromap.close()
            storage?.close()
            storage = null
            fallbackAttrs?.destroy(device)
            texture?.close()
        }
    }

    private inner class FrameSlot(
        val index: Int,
        private val storage: GpuBufferArena.Slice,
        private val tlasAs: AccelerationStructure,
        private val instancesBuf: GpuBufferArena.Slice,
        private val geometryTableBuf: GpuBufferArena.Slice,
        val capacity: Int,
    ) : AutoCloseable {
        private var leases = 0
        private var closed = false
        private var pinnedSnapshot: SceneSnapshot.Pin<CachedBlas>? = null
        private var pinnedDynamicSnapshot: SceneSnapshot.Pin<CachedBlas>? = null
        var tablesValid = false
        var initializedTerrainDescriptors = 0
        var previousHighWaterMark = 0
        var scratchSlice: GpuBufferArena.Slice? = null
        var scratchCapacity = 0L
        var terrainInstanceCount = 0
        var originX = 0
        var originY = 0
        var originZ = 0

        var activeGeometryTableSize: Long = 0L
            private set

        val tlasHandle: Long get() = tlasAs.handle()
        val instancesSlice: GpuBufferArena.Slice get() = instancesBuf
        val geometryTableSlice: GpuBufferArena.Slice get() = geometryTableBuf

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
            pinnedDynamicSnapshot?.markSubmitted(token)
        }
        @Synchronized fun adopt(
            newPin: SceneSnapshot.Pin<CachedBlas>,
            newDynamicPin: SceneSnapshot.Pin<CachedBlas>,
            token: GpuCompletionToken,
            geomTableSize: Long,
        ) {
            check(!closed) { "TLAS ring slot is closed" }
            val oldPin = pinnedSnapshot
            pinnedSnapshot = newPin
            oldPin?.close(freeList)
            pinnedDynamicSnapshot?.close(freeList)
            pinnedDynamicSnapshot = newDynamicPin
            activeGeometryTableSize = geomTableSize
            completionRing.markUsed(index, token)
            newPin.markSubmitted(token)
            newDynamicPin.markSubmitted(token)
            tablesValid = true
        }
        @Synchronized fun releaseSnapshot() {
            tablesValid = false
            val oldPin = pinnedSnapshot
            pinnedSnapshot = null
            oldPin?.close(freeList)
            pinnedDynamicSnapshot?.close(freeList)
            pinnedDynamicSnapshot = null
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
            scratchSlice?.close()
            scratchPoolBytes -= scratchCapacity
            scratchSlice = null
            scratchCapacity = 0L
        }
    }

    private class BlasRebuild(
        val key: Long,
        val input: SectionBuildPacket,
        val revision: Int,
        val debugBounds: AccelDebugBlas,
        val scratchOffset: Long,
        val micromap: OpacityMicromap,
    )

    internal data class GeometryTableRecord(
        val resolvedRecordsAddress: Long,
        val resolvedShadingAddress: Long,
        val fallbackAttrsAddress: Long,
        val shadingAddress: Long,
        val mediumCellsAddress: Long,
        val primitiveRefBase: Int,
        val primitiveCount: Int,
        val flags: Int,
        val revision: Int,
        val sectionX: Int,
        val sectionY: Int,
        val sectionZ: Int,
        val textureAddress: Long = 0L,
        val directLightCount: Int = 0,
    )

    companion object {
        private const val SECTION_BLOCK_SIZE = 16
        private const val TLAS_SIZING_CACHE_ENTRIES = 64
        /** Spread BLAS uploads across frames so first-load / move spikes do not spike frame time. */
        internal const val MAX_BLAS_BUILDS_PER_FRAME = 128
        private const val BLAS_BUILDS_PER_CALL = 32
        internal const val TLAS_RING_SIZE = 3
        internal const val MAX_BLAS_TRIANGLES_PER_FRAME = 120_000
        internal const val MAX_OPACITY_MICROTRIANGLES_PER_FRAME = 1_048_576L
        private const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
        /** Six device addresses plus eight uints; must match LuminaGeometryInfo in rt_query.glsl. */
        private const val GEOMETRY_INFO_BYTES = 80L
        private const val MAX_DYNAMIC_TRANSIENT_BYTES = 16L * 1024 * 1024
        internal const val GEOMETRY_FLAG_CUSTOM_TEXTURE = 1
        internal const val GEOMETRY_FLAG_DYNAMIC = 2
        internal const val GEOMETRY_FLAG_DIRECT = 4
        internal const val GEOMETRY_FLAG_PARTICLE = 16
        /** Instance mask bit owned by particles; light-visibility rays trace with 0x7F. */
        internal const val PARTICLE_INSTANCE_MASK = 0x80
        /** Instances holding glass/water also carry 0x40, so glass-only probes skip the rest. */
        internal const val GLASS_INSTANCE_MASK = 0x40
        /** The first-person body: path rays trace with 0xDF, so it only blocks light. */
        internal const val SHADOW_ONLY_INSTANCE_MASK = 0x20
        internal const val TERRAIN_INSTANCE_MASK = 0x1F
        /** Opaque and non-opaque are the only normal section BLAS geometries. */
        internal const val GEOMETRIES_PER_SLOT = 2
        internal const val MAX_SECTION_GEOMETRIES = 2
        internal const val SLOT_GEOMETRY_BYTES = GEOMETRIES_PER_SLOT * GEOMETRY_INFO_BYTES
        private const val UPLOAD_ARENA_BYTES = 64L * 1024L * 1024L
        private const val PERSISTENT_ARENA_CHUNK_BYTES = 64L * 1024L * 1024L
        private const val TRANSIENT_ARENA_BYTES = 96L * 1024L * 1024L
        private const val TLAS_INSTANCE_LIMIT_ENV = "LUMINA_HW_TLAS_INSTANCE_LIMIT"
        
        private const val TRACE_AS_PHASE_ENV = "LUMINA_TRACE_HW_AS_PHASE"
    }
}

package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.vk.AccelerationStructure
import me.snowmii.lumina.vk.BufferRange
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.GpuRingArena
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
import java.nio.ByteBuffer
import org.slf4j.LoggerFactory
import kotlin.math.max

internal fun tlasSlotCapacity(neededInstances: Int): Int {
    require(neededInstances in 0..(1 shl 30)) { "invalid TLAS instance count" }
    val minimum = neededInstances.coerceAtLeast(64)
    return if (minimum == 64) 64 else Integer.highestOneBit(minimum - 1) shl 1
}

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

internal inline fun sealUploadsIfAny(uploadCount: Int, seal: () -> Unit) {
    if (uploadCount > 0) seal()
}


internal class SceneAcceleration(
    private val context: VulkanContext,
    private val persistentArenaBytes: Long = queryAccelerationArenaBudget(context.requireVkPhysicalDevice()),
    private val terrainRecordBudgetNanos: Long = 750_000L,
    initialTerrainCapacity: Int = 8192,
    useDeviceMemoryBudget: Boolean = false,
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
        KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
        if (!BlasSizer.micromapsEnabled) 0 else org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT or
            org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
    private val persistentArena = GpuBufferArena(
        device, physicalDevice, PERSISTENT_ARENA_CHUNK_BYTES, arenaUsage, true, persistentArenaBytes,
    )
    private val deviceMemoryBudget = if (useDeviceMemoryBudget) DeviceLocalMemoryBudget.create(physicalDevice) else null
    private var nextMemoryBudgetSample = 0L
    private var persistentPressure = false
    private val transientArena = GpuRingArena(context, TRANSIENT_ARENA_BYTES, arenaUsage)
    private val completionRing = CompletionRing(TLAS_RING_SIZE)
    private val frameSlots = arrayOfNulls<FrameSlot>(TLAS_RING_SIZE)
    private val registry = SectionSlots(initialTerrainCapacity)
    private val proxyRequests = ProxyRequestReadback(context)
    private var proxyBlas: ProxyAabbBlas? = null
    private var txProxyBlas: ProxyAabbBlas? = null
    private val rebuiltPackets = ArrayList<SectionBuildPacket>()
    private val txRegisteredProxies = ArrayList<SectionIdentity>()
    private val registeredProxies = ArrayList<SectionIdentity>()
    private var committedFrameSlot = -1
    private var committedScene = SceneSnapshot<CachedBlas>(emptyMap(), copy = false)
    private val txEmptyBuilds = ArrayList<SectionBuildPacket>()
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
    private var txBlas: Map<Long, CachedBlas>? = null
    private var txVisibleKeys: Set<Long>? = null
    private var txRingSlot = -1
    private var txInstanceCount = 0
    private var txScratchAddress = 0L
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
    private val txRebuilt = ArrayList<SectionBuildPacket>(64)
    private var txCulled = ArrayList<Long>(64)
    private var cameraSectionX = Int.MIN_VALUE
    private var cameraSectionY = Int.MIN_VALUE
    private var cameraSectionZ = Int.MIN_VALUE
    private var lastQuickStamp = Long.MIN_VALUE
    private var commandPhaseSerial = 0L
    private val traceAsPhases = System.getenv(TRACE_AS_PHASE_ENV) == "1"
    @Volatile
    var ready: Boolean = false
        private set
    fun tlasHandle(): Long = frameSlots.getOrNull(committedFrameSlot)?.tlasHandle ?: 0L
    fun geometryTableHandle(): Long = frameSlots.getOrNull(committedFrameSlot)?.geometryTableSlice?.handle() ?: 0L
    fun geometryTableOffset(): Long = frameSlots.getOrNull(committedFrameSlot)?.geometryTableSlice?.offset ?: 0L
    fun geometryTableSize(): Long = frameSlots.getOrNull(committedFrameSlot)?.geometryTableSlice?.size ?: 0L
    internal fun reservedTerrainBytes(): Long = persistentArena.reservedBytes()

    fun debugSnapshot(): AccelDebugSnapshot {
        val blases = ArrayList<AccelDebugBlas>(committedBlas.size)
        for (key in committedVisibleKeys) {
            val blas = committedBlas[key] ?: continue
            blases += blas.debugBounds
        }
        for (slot in 0 until registry.highWaterMark) {
            if (!registry.isAllocated(slot) || registry.getBlas(slot) != null) continue
            val key = registry.sectionKey(slot)
            blases += computeSectionDebugBounds(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), 0)
                .copy(proxy = true)
        }
        return AccelDebugSnapshot(
            ready = ready && committedFrameSlot >= 0,
            tlasInstanceCount = blases.size,
            cameraSectionMinX = SectionPos.sectionToBlockCoord(cameraSectionX),
            cameraSectionMinY = SectionPos.sectionToBlockCoord(cameraSectionY),
            cameraSectionMinZ = SectionPos.sectionToBlockCoord(cameraSectionZ),
            blases = blases,
        )
    }
    fun beginFrame() {
        val completed = context.completedToken()
        transientArena.reclaim(completed)
    }

    fun pinCommittedScene(): SceneUse? {
        val slot = frameSlots.getOrNull(committedFrameSlot) ?: error("no committed TLAS ring slot")
        val requests = proxyRequests.acquire(slot.slotCount) ?: return null
        slot.acquire()
        return SceneUse(slot::markSubmitted, slot::release, requests)
    }

    fun pollRequestedSections(): List<SectionIdentity> = proxyRequests.poll().asList().mapNotNull(registry::identity)

    internal class SceneUse internal constructor(
        private val submit: (GpuCompletionToken) -> Unit,
        private val release: () -> Unit,
        private val requests: ProxyRequestReadback.Lease,
    ) : AutoCloseable {
        private var live = true
        val proxyRequestBufferHandle: Long get() = requests.bufferHandle
        val proxyRequestSizeBytes: Long get() = requests.sizeBytes
        fun clearProxyRequests(cmd: VkCommandBuffer) = requests.clear(cmd)
        fun recordProxyReadback(cmd: VkCommandBuffer) = requests.recordReadback(cmd)
        @Synchronized fun markSubmitted(token: GpuCompletionToken) {
            check(live) { "scene binding is closed" }
            submit(token)
            requests.markSubmitted(token)
        }
        @Synchronized override fun close() {
            if (!live) return
            live = false
            requests.close()
            release()
        }
    }

    fun commitUploads() {
        val next = txBlas ?: return
        val completionToken = requireNotNull(txCompletionToken) { "acceleration transaction was not enqueued" }
        txProxyBlas?.let { proxyBlas = it; txProxyBlas = null }
        val previousScene = committedScene
        val successorScene = if (next === previousScene.sections) previousScene else previousScene.successor(
            next,
            buildSet {
                addAll(txCulled)
                for (build in txRebuilt) add(build.key)
            },
        )
        successorScene.markUsed(completionToken)
        committedScene = successorScene
        committedVisibleKeys = requireNotNull(txVisibleKeys)
        if (successorScene !== previousScene) previousScene.release(context)
        if (txRingSlot >= 0) {
            if (txInstanceCount > 0) {
                val slot = requireNotNull(frameSlots[txRingSlot]) { "TLAS ring slot $txRingSlot missing" }
                slot.adopt(
                    successorScene.pin(),
                    completionToken,
                )
                slot.slotCount = registry.highWaterMark
                slot.writtenOrigin = slot.pendingOrigin
                slot.dirty.clear()
                committedFrameSlot = txRingSlot
            } else {
                committedFrameSlot = -1
            }
            for (slot in frameSlots) {
                if (slot != null && slot.index != committedFrameSlot) slot.releaseSnapshot()
            }
        }
        cameraSectionX = txCameraSectionX
        cameraSectionY = txCameraSectionY
        cameraSectionZ = txCameraSectionZ
        lastQuickStamp = txQuickStamp
        rebuiltPackets.clear()
        rebuiltPackets.addAll(txRebuilt)
        registeredProxies.clear()
        registeredProxies.addAll(txRegisteredProxies)
        val writtenSlot = if (txInstanceCount > 0) txRingSlot else -1
        for (slot in frameSlots) if (slot != null && slot.index != writtenSlot) slot.dirty.or(registry.changed)
        registry.changed.clear()
        ready = committedFrameSlot >= 0 && registry.activeCount > 0
        registry.commitTransaction()
        clearTx()
    }

    fun abandonUploads() {
        val next = txBlas ?: run {
            uploadArena.abortPending()
            transientArena.abortPending()
            return
        }
        if (txEnqueued) {
            txProxyBlas?.let { proxy -> context.retire(requireNotNull(txCompletionToken)) { proxy.close() } }
            txProxyBlas = null
            retireEnqueuedTransaction(next)
            registry.rollbackTransaction()
            markChangedSlotsDirty()
            clearTx()
            ready = committedFrameSlot >= 0 && registry.activeCount > 0
            lastQuickStamp = Long.MIN_VALUE
            return
        }
        uploadArena.abortPending()
        txProxyBlas?.close()
        txProxyBlas = null
        transientArena.abortPending()
        for ((key, value) in next) if (committedBlas[key] !== value) value.close()
        registry.rollbackTransaction()
        markChangedSlotsDirty()
        clearTx()
        ready = committedFrameSlot >= 0 && registry.activeCount > 0
        lastQuickStamp = Long.MIN_VALUE
    }

    private fun markChangedSlotsDirty() {
        for (slot in frameSlots) slot?.dirty?.or(registry.changed)
        registry.changed.clear()
    }

    private fun retireEnqueuedTransaction(next: Map<Long, CachedBlas>) {
        for ((key, value) in next) if (committedBlas[key] !== value) retireBlas(value)
        val token = txCompletionToken
        if (txRingSlot >= 0 && token != null) {
            completionRing.markUsed(txRingSlot, token)
        }
    }

    fun markTransactionEnqueued(token: GpuCompletionToken) {
        check(txBlas != null) { "cannot mark an empty acceleration transaction as enqueued" }
        sealUploadsIfAny(txUploadCount) { uploadArena.seal(token) }
        transientArena.seal(token)
        txEnqueued = true
        txCompletionToken = token
    }

    private fun clearTx() {
        txBlas = null
        txRegisteredProxies.clear()
        txEmptyBuilds.clear()
        txVisibleKeys = null
        txRingSlot = -1
        txInstanceCount = 0
        txScratchAddress = 0L
        txScratchBytes = 0L
        txScratchPooled = false
        txQuickStamp = Long.MIN_VALUE
        txEnqueued = false
        txCompletionToken = null
        txUploadCount = 0
        txRebuilt.clear()
        txCulled.clear()
    }

    fun sync(
        pendingUploads: List<SectionBuildPacket>,
        pendingRetires: List<SectionIdentity> = emptyList(),
        cameraSectionX: Int,
        cameraSectionY: Int,
        cameraSectionZ: Int,
        sectionRadius: Int,
        cmd: VkCommandBuffer,
        pendingProxies: List<SectionIdentity> = emptyList(),
    ): Boolean {
        if (!needsSync(
            cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius,
            pendingUploads.isNotEmpty() || pendingRetires.isNotEmpty() || pendingProxies.isNotEmpty(),
        )) return false

        val originChanged =
            cameraSectionX != this.cameraSectionX ||
                cameraSectionY != this.cameraSectionY ||
                cameraSectionZ != this.cameraSectionZ

        registry.beginTransaction()
        txBlas = committedBlas
        txVisibleKeys = committedVisibleKeys
        txRingSlot = -1
        txInstanceCount = 0
        txScratchAddress = 0L
        txScratchBytes = 0L
        txScratchPooled = false
        txRebuilt.clear()
        txCulled.clear()

        var dirty = false
        for (identity in pendingRetires) {
            val key = identity.key
            if (registry.holds(identity)) {
                mutableStateBlas().remove(key)
                registry.unregister(key)
                txCulled += key
                dirty = true
            }
        }
        if (pendingProxies.isNotEmpty() && proxyBlas == null) {
            txProxyBlas = ProxyAabbBlas.record(context, cmd)
        }
        for (identity in pendingProxies) {
            if (registry.holds(identity)) {
                txRegisteredProxies += identity
                continue
            }
            if (registry.getSlot(identity.key) < 0 && registry.activeCount >= SectionSlots.MAX_CAPACITY) continue
            if (identity.key in stateBlas) {
                mutableStateBlas().remove(identity.key)
                txCulled += identity.key
            }
            registry.register(identity.key, requireNotNull(proxyBlas ?: txProxyBlas).address, identity.incarnation)
            txRegisteredProxies += identity
            dirty = true
        }

        var maxScratch = 0L
        val persistentReserve = minOf(PERSISTENT_ARENA_CHUNK_BYTES, persistentArenaBytes / 8)
        if (pendingUploads.isNotEmpty() || pendingRetires.isNotEmpty()) refreshMemoryBudget()
        var persistentBytesRemaining = (persistentArena.reservationLimit / PERSISTENT_ARENA_CHUNK_BYTES *
            PERSISTENT_ARENA_CHUNK_BYTES - persistentArena.liveBytes()).coerceAtLeast(0L)
        val pendingRebuilds = ArrayList<BlasRebuild>(minOf(pendingUploads.size, MAX_BLAS_BUILDS_PER_FRAME))
        val buildPlanner = AccelerationBuildPlanner(
            MAX_BLAS_BUILDS_PER_FRAME,
            MAX_BLAS_TRIANGLES_PER_FRAME,
            (TRANSIENT_ARENA_BYTES - transientArena.liveBytes()).coerceAtLeast(0L),
        )
        val maximumNewInstances = pendingUploads.count { registry.getSlot(it.key) < 0 }
        var plannedTerrainCapacity = registry.capacity
        while ((registry.activeCount + maximumNewInstances) * 10 >= plannedTerrainCapacity * 9 &&
            plannedTerrainCapacity < SectionSlots.MAX_CAPACITY
        ) {
            plannedTerrainCapacity = minOf(maxOf(plannedTerrainCapacity + 1, plannedTerrainCapacity * 3 / 2),
                SectionSlots.MAX_CAPACITY)
        }
        val plannedInstanceCount = max(plannedTerrainCapacity, 1)
        val plannedTlas = queryTlasSizing(plannedInstanceCount)
        check(buildPlanner.reserveTransient(
            budgetAligned(plannedTlas.scratchBytes, scratchAlign),
        )) { "transient frame budget cannot fit TLAS scratch" }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_PLAN).use {
            try {
                persistentBytesRemaining = (persistentBytesRemaining - persistentReserve).coerceAtLeast(0L)
                for (input in pendingUploads) {
                    if (pendingRebuilds.size >= MAX_BLAS_BUILDS_PER_FRAME) break
                    if (input.epoch != GeometryStore.epoch()) continue
                    if (!registry.holds(input.key, input.incarnation)) continue
                    if (input.prepared.triangleCount == 0) {
                        txEmptyBuilds += input
                        continue
                    }
                    if (stateBlas[input.key]?.revision == input.revision) continue
                    val persistentBytes = input.cost.metadataBytes + input.cost.accelerationStorageBytes
                    if (persistentBytes > persistentBytesRemaining) {
                        persistentPressure = true
                        continue
                    }
                    val micromap = if (!BlasSizer.micromapsEnabled || input.opacity.indices.isEmpty()) null
                        else OpacityMicromap.create(device, input.opacity, ::allocPersistent)
                    val sizing = if (micromap == null) input.sizing else BlasSizer.querySizing(
                        input.prepared.geometryCounts, input.prepared.opaqueTriCount, input.opacity, micromap.handle)
                    if (sizing.scratchBytes > MAX_SCRATCH_BYTES || !buildPlanner.admit(input.cost, 1)) {
                        micromap?.close()
                        continue
                    }
                    persistentBytesRemaining -= persistentBytes
                    val scratchOffset = VulkanMemory.alignUp(maxScratch, scratchAlign)
                    maxScratch = scratchOffset + sizing.scratchBytes
                    pendingRebuilds += BlasRebuild(input.key, input, input.revision, input.debugBounds, scratchOffset,
                        sizing, micromap)
                }
                val instanceCount = plannedTerrainCapacity
                val willBuildTlas = pendingRebuilds.isNotEmpty() || txEmptyBuilds.isNotEmpty() || dirty || committedFrameSlot < 0 || originChanged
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
                for (rebuild in pendingRebuilds) rebuild.micromap?.close()
                throw failure
            }
        }

        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS).use {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS).use {
            if (pendingRebuilds.isNotEmpty()) {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TERRAIN).use {
                    LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_TERRAIN).use {
                        buildBlasBatched(pendingRebuilds, cmd)
                    }
                }
                dirty = true
            }
        }
        }
        for (input in txEmptyBuilds) {
            if (registry.getSlot(input.key) >= 0) {
                mutableStateBlas().remove(input.key)
                registry.unregister(input.key)
                txCulled += input.key
                dirty = true
            }
            txRebuilt += input
        }
        val visibleKeys = if (stateBlas === committedBlas) committedVisibleKeys else stateBlas.keys
        txVisibleKeys = visibleKeys
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TLAS).use {
            if (dirty || committedFrameSlot < 0 || originChanged) {
                if (pendingRebuilds.isNotEmpty()) {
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
        return true
    }

    fun invalidateAll() {
        check(txBlas == null) { "cannot invalidate during acceleration transaction" }
        val previousScene = committedScene
        committedScene = SceneSnapshot(emptyMap(), copy = false)
        committedVisibleKeys = emptySet()
        previousScene.release(context)
        for (slot in frameSlots) {
            slot?.releaseSnapshot()
        }
        committedFrameSlot = -1
        registry.clear()
        for (slot in frameSlots) slot?.writtenOrigin = Long.MIN_VALUE
        proxyRequests.invalidate()
        rebuiltPackets.clear()
        registeredProxies.clear()
        lastQuickStamp = Long.MIN_VALUE
        ready = false
    }

    fun prepareResourceReload() {
        if (txBlas != null) abandonUploads()
        invalidateAll()
    }

    fun reclaimReloadGeometry() {
        val reservedBefore = reservedTerrainBytes()
        beginFrame()
        persistentArena.trimEmptyChunks()
        nextMemoryBudgetSample = 0L
        me.snowmii.lumina.debug.MemoryLog.mark("atlas.geometry.reclaimed") {
            "terrain live=${persistentArena.liveBytes()} reserved=${reservedTerrainBytes()} previousReserved=$reservedBefore bytes"
        }
    }

    fun takeRebuiltPackets(): List<SectionBuildPacket> = rebuiltPackets.toList().also { rebuiltPackets.clear() }

    fun takePersistentPressure(): Boolean = persistentPressure.also { persistentPressure = false }

    fun takeRegisteredProxies(): List<SectionIdentity> = registeredProxies.toList().also { registeredProxies.clear() }

    fun needsSync(
        cameraSectionX: Int,
        cameraSectionY: Int,
        cameraSectionZ: Int,
        sectionRadius: Int,
        hasPendingUploads: Boolean,
    ): Boolean {
        if (hasPendingUploads) return true
        if ((committedBlas.isNotEmpty() || registry.activeCount > 0) && committedFrameSlot < 0) return true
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
        val totalActive = registry.activeCount
        if (totalActive == 0) {
            txInstanceCount = 0
            return
        }


        val origin = SectionPos.asLong(cameraSectionX, cameraSectionY, cameraSectionZ)
        val dirty = slot.dirty
        dirty.or(registry.changed)
        if (slot.writtenOrigin != origin) dirty.set(0, registry.highWaterMark)
        slot.pendingOrigin = origin

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TABLES).use {
            LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
                forEachDirtyRun(dirty, registry.highWaterMark) { start, end -> writeGeometryTable(cmd, slot, start, end) }
            }
        }

        val originX = SectionPos.sectionToBlockCoord(cameraSectionX)
        val originY = SectionPos.sectionToBlockCoord(cameraSectionY)
        val originZ = SectionPos.sectionToBlockCoord(cameraSectionZ)

        LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
            forEachDirtyRun(dirty, registry.highWaterMark) { start, end ->
                val bytes = (end - start) * 64L
                uploadInto(cmd, slot.instancesSlice, start * 64L, bytes) { host ->
                    var addr = MemoryUtil.memAddress(host)
                    for (s in start until end) {
                        writeInstanceDescriptor(addr, s, registry.getBlas(s), originX, originY, originZ, faceCulled = true)
                        addr += 64
                    }
                    host.position(bytes.toInt())
                }
            }

            GpuBarriers.afterTransfer(cmd)
        }

        var activePrimitiveCount = registry.highWaterMark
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

        txInstanceCount = totalActive
    }

    private inner class PreparedBlasBuild(
        val rebuild: BlasRebuild,
        var fallbackAttrs: GpuBufferArena.Slice?,
        var accelerationStorage: GpuBufferArena.Slice?,
        var acceleration: AccelerationStructure?,
        val tableRecords: List<GeometryTableRecord>,
        val positionAddress: Long,
        var micromap: OpacityMicromap?,
    ) {
        var opacityIndexAddress = 0L

        fun release() {
            acceleration?.destroy()
            accelerationStorage?.close()
            fallbackAttrs?.close()
            micromap?.close()
        }

        fun toCachedBlas(): CachedBlas {
            val cached = CachedBlas(
                requireNotNull(acceleration),
                requireNotNull(accelerationStorage),
                rebuild.revision,
                fallbackAttrs,
                tableRecords,
                rebuild.debugBounds.copy(triangleVertices = FloatArray(0)),
                rebuild.input.accel.mayContainGlass(),
                micromap,
            )
            acceleration = null
            accelerationStorage = null
            fallbackAttrs = null
            micromap = null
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
        var accelerationStorage: GpuBufferArena.Slice? = null
        var acceleration: AccelerationStructure? = null
        val micromap = rebuild.micromap
        try {
            val flattened = input.prepared
            val storageBytes = rebuild.sizing.storageBytes
            traceCommandPhase("BLAS_UPLOAD") {
                "section=${input.key} revision=${rebuild.revision} triangles=${flattened.triangleCount} " +
                    "geometries=${flattened.geometryCounts.contentToString()}"
            }
            val mediumCells = input.accel.mediumCells
            if (input.accel.triangleCount > 0) {
                fallbackAttrs = uploadTriangleRecords(cmd, input.accel.attrs, mediumCells)
            }
            val positionAddress = uploadTransientFloatArray(cmd, flattened.vertices)
            val fallbackAddress = fallbackAttrs?.deviceAddress(device) ?: 0L
            val mediumCellsAddress = if (mediumCells == null || fallbackAddress == 0L) 0L
                else fallbackAddress + input.accel.attrs.size * Int.SIZE_BYTES.toLong()
            accelerationStorage = persistentArena.allocate(
                storageBytes,
                alignments.accelerationStructureStorage(),
            )
            acceleration = AccelerationStructure.createOnRange(
                device,
                accelerationStorage.range,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
            )
            val geometryCount = flattened.geometryCounts.size
            val tableRecords = ArrayList<GeometryTableRecord>(geometryCount)
            var refBase = 0
            for (i in flattened.geometryCounts.indices) {
                val count = flattened.geometryCounts[i]
                val flags = GEOMETRY_FLAG_DIRECT
                tableRecords += GeometryTableRecord(
                    0L,
                    0L,
                    fallbackAddress,
                    0L,
                    mediumCellsAddress,
                    refBase,
                    count,
                    flags,
                    rebuild.revision,
                    input.sectionX,
                    input.sectionY,
                    input.sectionZ,
                    0L,
                    directLightCount = 0,
                )
                refBase += count
            }
            return PreparedBlasBuild(
                rebuild,
                fallbackAttrs,
                accelerationStorage,
                acceleration,
                tableRecords,
                positionAddress,
                micromap,
            )
        } catch (t: Throwable) {
            acceleration?.destroy()
            accelerationStorage?.close()
            fallbackAttrs?.close()
            micromap?.close()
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
        try {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_UPLOAD).use {
                LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_UPLOAD).use {
                    for (rebuild in pendingRebuilds) {
                        if (terrainBuilds > 0 && System.nanoTime() - terrainStart >= terrainRecordBudgetNanos) break
                        if (terrainBuilds == 0) terrainStart = System.nanoTime()
                        terrainBuilds++
                        preparedBuilds += prepareBlasBuild(rebuild, cmd)
                    }
                }
            }
            recordOpacityMicromaps(preparedBuilds, cmd)
            LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_BARRIER).use {
                GpuBarriers.afterTransfer(cmd)
            }

            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS_BUILD_CPU).use {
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
                        for (i in 0 until geometryCount) {
                            val opaque = i == 0 && input.prepared.opaqueTriCount > 0
                            val triCount = flattened.geometryCounts[i]
                            fillTriangleGeom(
                                stack,
                                geom[i],
                                prep.positionAddress + vertexBase * 12L,
                                triCount * 3 - 1,
                                opaque,
                            )
                            prep.micromap?.let { micromap ->
                                attachOpacityMicromap(stack, geom[i].geometry().triangles(), input.opacity, i,
                                    micromap.handle, prep.opacityIndexAddress + vertexBase / 3 * 4L)
                            }
                            ranges[i].primitiveCount(triCount).primitiveOffset(0).firstVertex(0).transformOffset(0)
                            vertexBase += triCount * 3
                        }

                        pInfos[b].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                            .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                            .flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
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
                    mutableStateBlas()[prep.rebuild.key] = built
                    registry.register(prep.rebuild.key, built)
                    txRebuilt += prep.rebuild.input
                }
            }
        } finally {
            for (prep in preparedBuilds) {
                prep.release()
            }
            for (i in preparedBuilds.size until pendingRebuilds.size) pendingRebuilds[i].micromap?.close()
        }
    }

    private fun recordOpacityMicromaps(preparedBuilds: List<PreparedBlasBuild>, cmd: VkCommandBuffer) {
        if (preparedBuilds.none { it.micromap != null }) return
        val scope = if (LuminaFrameProfiler.isCapturing())
            LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_OPACITY) else null
        scope.use {
            for (prep in preparedBuilds) {
                val micromap = prep.micromap ?: continue
                prep.opacityIndexAddress = micromap.record(cmd, prep.rebuild.input.opacity,
                    scratchAddress(prep.rebuild.scratchOffset)) { size, fill ->
                    val range = transientArena.allocate(size, OpacityMicromapData.ALIGNMENT)
                    uploadInto(cmd, range, fill)
                    transientArena.deviceAddress(range)
                }
            }
        }
    }

    private fun budgetAligned(size: Long, alignment: Long): Long =
        if (size == 0L) 0L else VulkanMemory.alignUp(max(size, Int.SIZE_BYTES.toLong()), alignment)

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

    private fun uploadTransientFloatArray(cmd: VkCommandBuffer, data: FloatArray): Long {
        val size = (data.size * Float.SIZE_BYTES).coerceAtLeast(Float.SIZE_BYTES).toLong()
        val range = transientArena.allocate(size, alignments.bufferDeviceAddress())
        uploadInto(cmd, range) { dst ->
            dst.asFloatBuffer().put(data)
            dst.position(data.size * Float.SIZE_BYTES)
        }
        return transientArena.deviceAddress(range)
    }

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
    ) = uploadInto(cmd, BufferRange(buffer.buffer, buffer.offset + offset, size), fill)

    private fun uploadInto(cmd: VkCommandBuffer, destination: BufferRange, fill: (ByteBuffer) -> Unit) {
        uploadArena.upload(cmd, destination, Int.SIZE_BYTES.toLong(), fill)
        txUploadCount++
    }

    private fun ensureScratch(needed: Long) {
        val neededWithAlign = needed + scratchAlign - 1L
        if (neededWithAlign > MAX_SCRATCH_BYTES) {
            error("AS scratch needed ${neededWithAlign}B exceeds cap ${MAX_SCRATCH_BYTES}B")
        }
        if (txScratchAddress != 0L && txScratchBytes >= neededWithAlign) return
        val slot = requireNotNull(frameSlots.getOrNull(txRingSlot)) { "scratch needs an acquired FIF slot" }
        val pooled = slot.scratchSlice
        if (pooled != null && slot.scratchCapacity >= neededWithAlign) {
            txScratchAddress = pooled.deviceAddress(device)
            txScratchBytes = slot.scratchCapacity
            txScratchPooled = true
            return
        }
        val grown = max(neededWithAlign, max(txScratchBytes, 256L * 1024L))
        txScratchBytes = grown.coerceAtMost(MAX_SCRATCH_BYTES)
        val canPool = pooled == null && scratchPoolBytes + txScratchBytes <= MAX_POOLED_SCRATCH_BYTES
        txScratchPooled = canPool
        txScratchAddress = if (canPool) {
            val replacement = allocPersistent(txScratchBytes, scratchAlign)
            slot.scratchSlice = replacement
            slot.scratchCapacity = txScratchBytes
            scratchPoolBytes += txScratchBytes
            replacement.deviceAddress(device)
        } else {
            transientArena.deviceAddress(transientArena.allocate(txScratchBytes, scratchAlign))
        }
    }

    private fun scratchAddress(offset: Long = 0L): Long {
        check(txScratchAddress != 0L) { "AS scratch buffer missing" }
        return (txScratchAddress + offset).also(alignments::requireScratchAddress)
    }

    private inline fun traceCommandPhase(phase: String, details: () -> String) {
        if (!traceAsPhases) return
        commandPhaseSerial++
        logger.warn("[DEBUG-AS-PHASE] serial={} phase={} {}", commandPhaseSerial, phase, details())
    }

    private fun refreshMemoryBudget() {
        val source = deviceMemoryBudget ?: return
        val now = System.nanoTime()
        if (now < nextMemoryBudgetSample) return
        nextMemoryBudgetSample = now + 250_000_000L
        val growth = source.sample() ?: return
        if (growth == 0L) persistentArena.trimEmptyChunks()
        persistentArena.reservationLimit = persistentArena.reservedBytes() + growth
    }

    private fun allocPersistent(size: Long, alignment: Long): GpuBufferArena.Slice =
        persistentArena.allocate(size, alignment)

    private fun ensureFrameSlot(index: Int, neededInstances: Int) {
        val current = frameSlots[index]
        val targetCapacity = tlasSlotCapacity(neededInstances)
        if (current != null && current.capacity >= targetCapacity) return
        val replacement = allocateFrameSlot(index, targetCapacity)
        frameSlots[index] = replacement
        if (current != null) {
            context.retire(retirementToken()) { current.close() }
        }
    }

    private fun allocateFrameSlot(index: Int, capacity: Int): FrameSlot {
        val totalCapacity = capacity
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
        faceCulled: Boolean,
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
            val instanceFlags = if (faceCulled) 0 else KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR
            MemoryUtil.memPutInt(addr + 52, instanceFlags shl 24)
            MemoryUtil.memPutLong(addr + 56, blas.address)
        } else if (faceCulled && registry.isAllocated(slotId)) {
            val key = registry.sectionKey(slotId)
            MemoryUtil.memSet(addr, 0, 64)
            MemoryUtil.memPutFloat(addr, 1f)
            MemoryUtil.memPutFloat(addr + 20, 1f)
            MemoryUtil.memPutFloat(addr + 40, 1f)
            MemoryUtil.memPutFloat(addr + 12, (SectionPos.sectionToBlockCoord(SectionPos.x(key)) - originX).toFloat())
            MemoryUtil.memPutFloat(addr + 28, (SectionPos.sectionToBlockCoord(SectionPos.y(key)) - originY).toFloat())
            MemoryUtil.memPutFloat(addr + 44, (SectionPos.sectionToBlockCoord(SectionPos.z(key)) - originZ).toFloat())
            MemoryUtil.memPutInt(addr + 48, (0x20 shl 24) or (slotId * GEOMETRIES_PER_SLOT))
            MemoryUtil.memPutLong(addr + 56, registry.getBlasAddress(slotId))
        } else {
            MemoryUtil.memSet(addr, 0, 64)
        }
    }

    private inline fun forEachDirtyRun(dirty: java.util.BitSet, limit: Int, write: (Int, Int) -> Unit) {
        var start = dirty.nextSetBit(0)
        while (start in 0 until limit) {
            var end = dirty.nextClearBit(start)
            var next = dirty.nextSetBit(end)
            while (next in 0 until limit && next - end < DIRTY_RUN_MERGE_GAP) {
                end = dirty.nextClearBit(next)
                next = dirty.nextSetBit(end)
            }
            write(start, minOf(end, limit))
            start = next
        }
    }

    private fun writeGeometryTable(cmd: VkCommandBuffer, slot: FrameSlot, start: Int, end: Int) {
        val bytes = (end - start) * SLOT_GEOMETRY_BYTES
        uploadInto(cmd, slot.geometryTableSlice, start * SLOT_GEOMETRY_BYTES, bytes) { host ->
            var addr = MemoryUtil.memAddress(host)
            for (s in start until end) {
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

    private fun retirementToken(): GpuCompletionToken = txCompletionToken ?: context.lastSubmittedToken()

    private fun retireBlas(blas: CachedBlas) {
        context.retire(requireNotNull(txCompletionToken)) { blas.close() }
    }

    override fun close() {
        if (txEnqueued) {
            context.waitForDeviceIdle()
            context.completeAfterDeviceIdle()
        }
        abandonUploads()
        context.waitForDeviceIdle()
        context.completeAfterDeviceIdle()
        proxyRequests.close()
        proxyBlas?.close()
        proxyBlas = null
        val previousScene = committedScene
        committedScene = SceneSnapshot(emptyMap(), copy = false)
        previousScene.release(context)
        for (i in 0..<TLAS_RING_SIZE) {
            val slot = frameSlots[i]
            frameSlots[i] = null
            slot?.close()
        }
        committedFrameSlot = -1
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
        val debugBounds: AccelDebugBlas,
        val glass: Boolean = true,
        private val micromap: OpacityMicromap? = null,
    ) : SnapshotResource(context.lastSubmittedToken()) {
        private var acceleration: AccelerationStructure? = acceleration
        private var storage: GpuBufferArena.Slice? = storage
        val handle: Long get() = requireNotNull(acceleration).handle()
        val address: Long = requireNotNull(acceleration).deviceAddress()

        override fun close() {
            val ownedAcceleration = acceleration ?: return
            acceleration = null
            ownedAcceleration.destroy()
            micromap?.close()
            storage?.close()
            storage = null
            fallbackAttrs?.destroy(device)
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
        private var releasePending = false
        var scratchSlice: GpuBufferArena.Slice? = null
        var scratchCapacity = 0L
        var slotCount = 0
        val dirty = java.util.BitSet()
        var writtenOrigin = Long.MIN_VALUE
        var pendingOrigin = Long.MIN_VALUE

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
            if (leases == 0 && releasePending) releaseSnapshotNow()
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
        ) {
            check(!closed && leases == 0) { "TLAS ring slot is closed or pinned" }
            val oldPin = pinnedSnapshot
            pinnedSnapshot = newPin
            oldPin?.close(context)
            completionRing.markUsed(index, token)
            newPin.markSubmitted(token)
        }
        @Synchronized fun releaseSnapshot() {
            if (leases != 0) {
                releasePending = true
                return
            }
            releaseSnapshotNow()
        }
        private fun releaseSnapshotNow() {
            releasePending = false
            val oldPin = pinnedSnapshot
            pinnedSnapshot = null
            oldPin?.close(context)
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
        val sizing: BlasSizing,
        val micromap: OpacityMicromap?,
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
        private const val TLAS_SIZING_CACHE_ENTRIES = 64
        internal const val MAX_BLAS_BUILDS_PER_FRAME = 128
        private const val BLAS_BUILDS_PER_CALL = 32
        internal const val TLAS_RING_SIZE = 3
        internal const val MAX_BLAS_TRIANGLES_PER_FRAME = 120_000
        private const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
        private const val GEOMETRY_INFO_BYTES = 80L
        private const val MAX_POOLED_SCRATCH_BYTES = 16L * 1024 * 1024
        internal const val GEOMETRY_FLAG_CUSTOM_TEXTURE = 1
        internal const val GEOMETRY_FLAG_DIRECT = 4
        internal const val GEOMETRY_FLAG_PARTICLE = 16
        internal const val GLASS_INSTANCE_MASK = 0x40
        internal const val TERRAIN_INSTANCE_MASK = 0x1F
        internal const val GEOMETRIES_PER_SLOT = 2
        internal const val MAX_SECTION_GEOMETRIES = 2
        internal const val SLOT_GEOMETRY_BYTES = GEOMETRIES_PER_SLOT * GEOMETRY_INFO_BYTES
        private const val UPLOAD_ARENA_BYTES = 64L * 1024L * 1024L
        private const val PERSISTENT_ARENA_CHUNK_BYTES = 64L * 1024L * 1024L
        private const val TRANSIENT_ARENA_BYTES = 96L * 1024L * 1024L
        private const val DIRTY_RUN_MERGE_GAP = 64
        private const val TLAS_INSTANCE_LIMIT_ENV = "LUMINA_HW_TLAS_INSTANCE_LIMIT"

        private const val TRACE_AS_PHASE_ENV = "LUMINA_TRACE_HW_AS_PHASE"
    }
}

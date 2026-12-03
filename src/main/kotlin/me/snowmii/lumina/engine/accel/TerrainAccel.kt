package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.SelfMode
import me.snowmii.lumina.debug.AccelCaptureStats
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.debug.MemoryLog
import me.snowmii.lumina.debug.ReferenceScenario
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.vk.AccelerationStructure
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.FrameArena
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuBufferPool
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.GpuMemoryExhaustedException
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.EXTOpacityMicromap
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkAccelerationStructureInstanceKHR
import org.lwjgl.vulkan.VkAccelerationStructureTrianglesOpacityMicromapEXT
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCopyAccelerationStructureInfoKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkMicromapUsageEXT
import org.lwjgl.vulkan.VkQueryPoolCreateInfo
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import kotlin.collections.ArrayDeque
import kotlin.collections.ArrayList
import kotlin.collections.HashMap
import kotlin.collections.HashSet
import kotlin.collections.List
import kotlin.collections.asReversed
import kotlin.collections.count
import kotlin.collections.emptyList
import kotlin.collections.forEach
import kotlin.collections.isEmpty
import kotlin.collections.listOf
import kotlin.collections.map
import kotlin.collections.plusAssign
import kotlin.collections.set
import kotlin.collections.sumOf
import kotlin.collections.toList
import kotlin.collections.withIndex
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

private val logger = LoggerFactory.getLogger("lumina-hwrt")

/** Instance and geometry-table layout shared with `rt_query.glsl` (`LuminaGeometryInfo`, instance masks). */
internal object TerrainLayout {
    const val GEOMETRY_RECORD_BYTES = 24L
    const val TERRAIN_GEOMETRIES_PER_SLOT = 2
    const val TERRAIN_GEOMETRY_BYTES = TERRAIN_GEOMETRIES_PER_SLOT * GEOMETRY_RECORD_BYTES
    const val BLOCK_ATLAS_TEXTURE_INDEX = 0
    const val GEOMETRY_TRIANGLES_OFFSET = 0L
    const val GEOMETRY_TEXTURE_INDEX_OFFSET = 8L
    const val GEOMETRY_LIGHT_BASE_OFFSET = 12L
    const val GEOMETRY_QUAD_COUNT_OFFSET = 16L
    const val GEOMETRY_FLAGS_OFFSET = 20L
    const val INDEXED_TEXTURE_FLAG = 1
    const val VERTEX_ALPHA_FLAG = 1 shl 1
    const val GRAYSCALE_TEXTURE_FLAG = 1 shl 2
    const val MATERIAL_TEXTURES_FLAG = 1 shl 3
    const val PARTICLE_FLAG = 1 shl 4
    const val DIRECT_RADIANCE_FLAG = 1 shl 5
    const val INSTANCE_CUSTOM_INDEX_COUNT = 1 shl 24
    const val VERTICES_PER_TRIANGLE = 3
    const val VERTEX_BYTES = 3L * Float.SIZE_BYTES
    const val TERRAIN_MASK = 0x1F
    const val PROXY_MASK = 0x20
    const val GLASS_MASK = 0x40
    const val VIEWER_MASK = 0x80
    val INSTANCE_BYTES = VkAccelerationStructureInstanceKHR.SIZEOF.toLong()

    fun terrainGeometryIndex(slot: Int): Int = slot * TERRAIN_GEOMETRIES_PER_SLOT
}

internal class TerrainBlas(
    val section: TerrainSections.Section,
    private val acceleration: AccelerationStructure,
    val storage: GpuBufferPool.Slice,
    val records: GpuBufferPool.Slice,
    private val micromap: OpacityMicromap?,
    val geometries: List<BlasGeometry>,
    val glass: Boolean,
    val debugBounds: AccelDebugBlas,
    private val onClose: (TerrainBlas) -> Unit,
) : AutoCloseable {
    val handle: Long get() = acceleration.handle()
    val address: Long get() = acceleration.deviceAddress()
    val recordsAddress: Long
        get() {
            val address = records.deviceAddress()
            check(address % TriangleRecord.DEVICE_ALIGNMENT == 0L) { "Misaligned terrain record address: $address" }
            return address
        }
    val storageBytes: Long get() = storage.size
    private var closed = false
    private var ownsGeometry = true

    /** A BLAS on [compacted] that takes over this one's triangle records and micromap; this one keeps only its storage. */
    fun moveInto(compacted: AccelerationStructure, compactedStorage: GpuBufferPool.Slice): TerrainBlas {
        check(ownsGeometry && !closed) { "terrain BLAS geometry already moved" }
        ownsGeometry = false
        return TerrainBlas(section, compacted, compactedStorage, records, micromap, geometries, glass, debugBounds, onClose)
    }

    override fun close() {
        if (closed) return
        closed = true
        acceleration.close()
        storage.close()
        if (ownsGeometry) {
            micromap?.close()
            records.close()
        }
        onClose(this)
    }
}

/** Owns the GPU side of terrain: section BLASes, the TLAS ring and the ray-hit readback. Render thread only. */
object TerrainAccel : AutoCloseable {
    class Bindings internal constructor(
        val context: VulkanContext,
        val tlasHandle: Long,
        val geometryTableHandle: Long,
        val geometryTableOffset: Long,
        val geometryTableSize: Long,
        val anchorVersion: Long,
        private val slot: TlasSlot,
        private val requests: ProxyRequestReadback.Lease,
    ) : AutoCloseable {
        val proxyRequestBufferHandle: Long get() = requests.bufferHandle
        val proxyRequestSizeBytes: Long get() = requests.sizeBytes
        fun clearProxyRequests(commandBuffer: VkCommandBuffer) = requests.clear(commandBuffer)
        fun recordProxyReadback(commandBuffer: VkCommandBuffer) = requests.recordReadback(commandBuffer)
        fun markSubmitted(token: GpuCompletionToken) {
            slot.markUsed(token)
            requests.markSubmitted(token)
        }
        override fun close() = requests.close()
    }

    private var context: VulkanContext? = null
    private var gpu: TerrainGpu? = null
    private var committedAnchor: StationaryWorldAnchor? = null

    init {
        VulkanContext.onRegistered { registered ->
            closeGpu()
            context = registered
        }
    }

    fun install() = Unit

    internal fun worldAnchor(): StationaryWorldAnchor? = committedAnchor

    fun memorySummary(): String = gpu?.memorySummary() ?: "terrain not created"

    internal fun visualRevision(): Long = gpu?.visualRevision ?: 0L

    fun beginFrame(sections: TerrainSections): Boolean {
        if (!HardwareRaySupport.available()) return false
        val active = gpu ?: createGpu() ?: return false
        active.beginFrame(sections)
        return true
    }

    internal fun readRequests(sections: TerrainSections) {
        requireNotNull(gpu).readRequests(sections)
    }

    internal fun frame(
        sections: TerrainSections, camera: Vec3, renderDistanceBlocks: Int, features: FeatureScene,
        capture: FeatureCapture?, selfMode: SelfMode,
    ) {
        val active = requireNotNull(gpu)
        val anchor = committedAnchor?.select(camera.x, camera.y, camera.z, renderDistanceBlocks)
            ?: StationaryWorldAnchor.at(camera.x, camera.y, camera.z)
        if (capture == null) features.clear(SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ))
        try {
            committedAnchor = if (active.update(sections, anchor, camera, features, capture,
                    ReferenceScenario.worldFeaturesVisible, selfMode)) anchor else null
        } catch (failure: RuntimeException) {
            if (generateSequence<Throwable>(failure) { it.cause }.any { it is GpuMemoryExhaustedException }) {
                active.reportPressure(failure)
            } else {
                logger.warn("Terrain acceleration failed; disabling hardware rays for this session", failure)
                HardwareRaySupport.disableAfterFailure(failure.message ?: "terrain acceleration failed")
            }
        }
    }

    fun bindingsFor(candidate: VulkanContext): Bindings? {
        if (context !== candidate) return null
        return gpu?.bindings(committedAnchor ?: return null)
    }

    /** Forgets the committed TLAS after [sections] renumbered its slots (resource reload or level change). */
    fun invalidate(sections: TerrainSections) {
        committedAnchor = null
        gpu?.invalidate(sections)
    }

    fun releaseWorld(sections: TerrainSections) {
        committedAnchor = null
        if (gpu == null) return
        waitForDeviceIdle()
        closeGpu()
        sections.retired.clear()
    }

    fun waitForDeviceIdle() {
        val active = context ?: return
        active.waitForDeviceIdle()
        active.completeAfterDeviceIdle()
    }

    fun debugSnapshot(sections: TerrainSections): AccelDebugSnapshot? {
        val active = gpu ?: return null
        val anchor = committedAnchor
        val blases = ArrayList<AccelDebugBlas>()
        for (index in 0 until sections.instanceCount) {
            val section = sections.slot(index) ?: continue
            blases += section.blas?.debugBounds?.copy(rayActive = sections.isSectionActive(section))
                ?: if (section.state == SectionState.EMPTY) continue else
                    computeSectionDebugBounds(SectionPos.x(section.key), SectionPos.y(section.key), SectionPos.z(section.key), 0)
                        .copy(proxy = true)
        }
        active.committed?.features?.forEach {
            it.debugBounds?.let { bounds -> blases += bounds.copy(feature = true, rayActive = true) }
        }
        return AccelDebugSnapshot(
            ready = anchor != null && active.committed != null,
            tlasInstanceCount = blases.size,
            cameraSectionMinX = SectionPos.sectionToBlockCoord(anchor?.sectionX ?: 0),
            cameraSectionMinY = SectionPos.sectionToBlockCoord(anchor?.sectionY ?: 0),
            cameraSectionMinZ = SectionPos.sectionToBlockCoord(anchor?.sectionZ ?: 0),
            blases = blases,
        )
    }

    override fun close() {
        committedAnchor = null
        if (gpu != null) waitForDeviceIdle()
        closeGpu()
    }

    private fun createGpu(): TerrainGpu? {
        val active = context ?: return null
        return runCatching { TerrainGpu(active) }.onSuccess { gpu = it }.getOrElse { failure ->
            logger.warn("Terrain acceleration init failed", failure)
            HardwareRaySupport.disableAfterFailure(failure.message ?: "terrain acceleration init failed")
            null
        }
    }

    private fun closeGpu() {
        gpu?.close()
        gpu = null
    }

    class TlasSlot internal constructor(
        internal val capacity: Int,
        private val storage: DeviceBuffer,
        internal val tlas: AccelerationStructure,
        internal val instances: DeviceBuffer,
        internal val instancesAddress: Long,
        internal val geometryTable: DeviceBuffer,
        private val scratch: DeviceBuffer,
        internal val scratchAddress: Long,
    ) : AutoCloseable {
        internal var origin = Long.MIN_VALUE
        internal var needsFullInit = true
        internal val dirtySlots = BitSet()
        internal var count = 0
        internal var terrainCount = 0
        internal var worldFeaturesVisible = true
        internal var selfMode = SelfMode.LIGHTING_ONLY
        internal var sceneRevision = 0L
        internal var metadataBytes = 0L
        internal var features: List<FeatureInstance> = emptyList()
        internal var lastUse: GpuCompletionToken? = null
            private set

        internal fun markUsed(token: GpuCompletionToken) {
            if (lastUse?.let { it < token } != false) lastUse = token
            for (feature in features) feature.slot.markUsed(token)
        }

        override fun close() {
            tlas.close()
            storage.close()
            instances.close()
            geometryTable.close()
            scratch.close()
        }
    }
}

private class CompactionQueryPool(val handle: Long, val capacity: Int) {
    var available = false
}

private class CompactionBatch(val queries: CompactionQueryPool, val builds: List<Pair<TerrainSections.Section, TerrainBlas>>) {
    lateinit var token: GpuCompletionToken
}

private class BlasBuild(val handle: Long, val geometries: List<BlasGeometry>, val positions: Long, val scratch: Long,
    val flags: Int, val opacity: OpacityMicromap.Build? = null, val pose: GpuPoseDispatch? = null)

private class TerrainBuild(val blas: TerrainBlas, val packet: SectionBuildPacket, val input: BlasBuild)

internal class DynamicBlasSlot(
    val storageCapacity: Long,
    private val storage: DeviceBuffer,
    private val acceleration: AccelerationStructure,
    val recordsCapacity: Long,
    val records: DeviceBuffer,
    val recordsAddress: Long,
) : AutoCloseable {
    val handle: Long get() = acceleration.handle()
    val address: Long get() = acceleration.deviceAddress()
    var geometries: List<BlasGeometry> = emptyList()
    var debugBounds: AccelDebugBlas? = null
    var lastUse: GpuCompletionToken? = null
        private set

    fun markUsed(token: GpuCompletionToken) {
        if (lastUse?.let { it < token } != false) lastUse = token
    }

    override fun close() {
        acceleration.close()
        storage.close()
        records.close()
    }
}

internal class FeatureInstance(val slot: DynamicBlasSlot, val key: Long, val mask: Int) {
    val address: Long get() = slot.address
    val recordsAddress: Long get() = slot.recordsAddress
    val geometries: List<BlasGeometry> get() = slot.geometries
    val debugBounds: AccelDebugBlas? get() = slot.debugBounds
}

internal class TerrainGpu(
    private val context: VulkanContext,
    private val beforeTlasMetadataAllocation: (() -> Unit)? = null,
) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val scratchAlignment = VulkanMemory.scratchAlignment(context.requireVkPhysicalDevice()).also { BlasSizer.setContext(device) }
    private val transientUsage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
        VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
        if (!BlasSizer.micromapsEnabled) 0 else EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
    private val recordUsage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
        VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
    private val blasUsage = AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or
        VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
    private var frameBlases = 0
    private var frameTerrainBlases = 0
    private var frameFeatureBlases = 0
    private var frameStagedBytes = 0L
    private var frameGrownBytes = 0L
    private var frameTlasMetadataBytes = 0L
    private var firstBuilds = 0L
    private var rebuilds = 0L
    private val recordsPool = GpuBufferPool(device, recordUsage, TriangleRecord.DEVICE_ALIGNMENT, "lumina-terrain-records")
    private val blasPool = GpuBufferPool(device, blasUsage, AS_STORAGE_ALIGNMENT, "lumina-terrain-blas")
    private val uncompactedPool = GpuBufferPool(device, blasUsage, AS_STORAGE_ALIGNMENT, "lumina-terrain-uncompacted")
    private val transient = FrameArena(
        timedGrowth("transient") { DeviceBuffer.createDeviceLocal(device, it, transientUsage, true) },
    ) { it.deviceAddress(device) }
    private val staging = FrameArena(
        timedGrowth("staging") { DeviceBuffer.createStaging(device, it) },
        DeviceBuffer::mappedAddress,
    )
    private val proxyRequests = ProxyRequestReadback(context)
    private val ring = ArrayList<TerrainAccel.TlasSlot>()
    private val blases = HashSet<TerrainBlas>()
    private var proxyBlas: ProxyAabbBlas? = null
    private var buildStack = MemoryStack.create(BUILD_STACK_BYTES)
    private var lastBlasBatch: GpuCompletionToken? = null
    private val compactionQueryPools = ArrayList<CompactionQueryPool>()
    private val compactions = ArrayDeque<CompactionBatch>()
    private var recordedCompaction: CompactionBatch? = null
    private var compactedBytesSaved = 0L
    private var pressured = false
    private var publicationPending = false
    private var featureTextureRevision = 0L
    private var publishedFeatureTextureRevision = 0L
    var visualRevision = 0L
        private set
    private val featureGeometry = FeatureGeometryGroups()
    private var poseExpander: GpuPoseExpander? = null
    private val featureRing = ArrayList<DynamicBlasSlot>()
    private var worldFeature: DynamicBlasSlot? = null
    private var viewerBody: DynamicBlasSlot? = null
    private var requestedSelfMode = SelfMode.LIGHTING_ONLY
    var committed: TerrainAccel.TlasSlot? = null
        private set

    fun beginFrame(sections: TerrainSections) {
        val completed = context.completedToken()
        transient.reclaim(completed)
        staging.reclaim(completed)
        sections.refreshLandedFrontier()
    }

    fun readRequests(sections: TerrainSections) {
        proxyRequests.poll(onFrame = sections::beginRayVisibilityReadback, onHit = sections::requestHit)
    }

    /** Commits the active terrain around [anchor], including an empty TLAS when a loaded area has no geometry. */
    fun update(sections: TerrainSections, anchor: StationaryWorldAnchor, camera: Vec3,
        features: FeatureScene? = null, capture: FeatureCapture? = null, worldFeaturesVisible: Boolean = true,
        selfMode: SelfMode = SelfMode.LIGHTING_ONLY): Boolean {
        val previous = committed
        requestedSelfMode = selfMode
        val retryingPublication = publicationPending
        val ready = if (lastBlasBatch?.let(context::isComplete) == false) emptyList()
            else sections.readySections(camera)
        val origin = SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ)
        if (features != null) try {
            if (capture != null) features.update(capture, origin, selfMode != SelfMode.HIDDEN, worldFeaturesVisible, sections)
        } finally {
            featureTextureRevision = features.textureRevision
        }
        val compactionReady = compactions.firstOrNull()?.token?.let(context::isComplete) == true
        val featureChanges = features != null &&
            (!features.isEmpty || worldFeature != null || viewerBody != null)
        if (!publicationPending && featureTextureRevision == publishedFeatureTextureRevision &&
            ready.isEmpty() && !compactionReady && sections.changed.isEmpty &&
            previous?.origin == origin && previous.worldFeaturesVisible == worldFeaturesVisible &&
            previous.selfMode == selfMode && !featureChanges) {
            recordFrameAccelStats(sections, features, previous.features)
            return true
        }
        try {
            val featureCapacity = if (features == null) 0 else FEATURE_INSTANCES
            if (!sections.hasLoadedColumns && sections.instanceCount == 0 && ready.isEmpty() &&
                previous == null && (features == null || features.isEmpty)) {
                dropCommitted(sections)
                return false
            }
            val packets = ready.map { section -> section to requireNotNull(section.ready) }
            val capacity = sections.instanceCount + packets.count { (section, packet) -> section.slot < 0 && !packet.empty } +
                featureCapacity
            val slot = acquireSlot(Mth.smallestEncompassingPowerOfTwo(maxOf(1, capacity)), origin)
            val commandBuffer = context.allocateRecordingCommandBuffer()
            publicationPending = true
            var built = false
            var updateSource: TerrainAccel.TlasSlot? = null
            var tail = previous?.features ?: emptyList()
            val recorded = runCatching {
                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL).use {
                    val proxy = proxyBlas ?: ProxyAabbBlas.record(context, commandBuffer).also { proxyBlas = it }
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS).use {
                        compact(commandBuffer, sections)
                        built = buildBlases(commandBuffer, sections, packets, features.takeIf { featureChanges }, origin)
                        if (features != null) tail = featureTail(features, origin, worldFeaturesVisible, selfMode)
                    }
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TLAS).use {
                        val canUpdateTlas = ready.isEmpty() && !compactionReady &&
                            sections.changed.isEmpty && previous != null && previous !== slot && !slot.needsFullInit &&
                            previous.origin == origin && slot.origin == origin &&
                            previous.terrainCount == sections.instanceCount && slot.terrainCount == sections.instanceCount &&
                            previous.features.size == tail.size
                        if (canUpdateTlas) updateSource = previous
                        writeTlas(commandBuffer, sections, anchor, proxy.address, slot, tail,
                            updateSource?.tlas?.handle() ?: VK10.VK_NULL_HANDLE)
                    }
                }
            }
            val submitted = context.enqueueOnEngineEncoder(commandBuffer)
            transient.seal(submitted)
            staging.seal(submitted)
            poseExpander?.retireSubmitted(submitted)
            slot.markUsed(submitted)
            updateSource?.markUsed(submitted)
            worldFeature?.markUsed(submitted)
            viewerBody?.markUsed(submitted)
            if (built) lastBlasBatch = submitted
            recordedCompaction?.let {
                it.token = submitted
                compactions.addLast(it)
            }
            recordedCompaction = null
            if (recorded.isFailure) {
                slot.needsFullInit = true
                slot.features = emptyList()
            }
            recorded.getOrThrow()
            slot.features = tail
            slot.worldFeaturesVisible = worldFeaturesVisible
            slot.selfMode = selfMode
            commit(sections, slot, origin, submitted, retryingPublication)
            recordFrameAccelStats(sections, features, slot.features)
            return true
        } finally {
            resetFrameCounters()
            featureGeometry.clear()
        }
    }

    private fun resetFrameCounters() {
        frameBlases = 0
        frameTerrainBlases = 0
        frameFeatureBlases = 0
        frameStagedBytes = 0L
        frameGrownBytes = 0L
        frameTlasMetadataBytes = 0L
    }

    private fun recordFrameAccelStats(sections: TerrainSections, features: FeatureScene?, tail: List<FeatureInstance>) {
        if (!LuminaFrameProfiler.isObserving()) {
            resetFrameCounters()
            return
        }
        LuminaFrameProfiler.recordAccel(
            AccelCaptureStats(
                blases = frameBlases,
                stagedBytes = frameStagedBytes,
                grownBytes = frameGrownBytes,
                tlasMetadataBytes = frameTlasMetadataBytes,
                terrainBlases = frameTerrainBlases,
                featureBlases = frameFeatureBlases,
                terrainInstances = sections.instanceCount,
                tlasInstances = committed?.count ?: (sections.instanceCount + tail.size),
                worldFeatureTris = worldFeature?.debugBounds?.triangleCount ?: 0,
                posedFeatureTris = features?.posedTriangles ?: 0,
                viewerFeatureTris = viewerBody?.debugBounds?.triangleCount ?: 0,
                textureUsed = HardwarePathTracer.textureUsed(),
                textureCapacity = HardwarePathTracer.textureCapacity(),
            )
        )
        resetFrameCounters()
    }

    private fun timedGrowth(arena: String, create: (Long) -> DeviceBuffer): (Long) -> DeviceBuffer = { bytes ->
        val buffer = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_GROW).use { create(bytes) }
        frameGrownBytes += bytes
        MemoryLog.mark("terrain.$arena.grew")
        buffer
    }

    fun memorySummary(): String =
        "terrain records ${recordsPool.memorySummary()}, " +
            "blas ${blasPool.memorySummary()}, " +
            "uncompacted ${uncompactedPool.memorySummary()}, " +
            "blases ${blases.size}, first builds $firstBuilds, rebuilds $rebuilds, compaction saved ${compactedBytesSaved shr 20} MiB"

    fun bindings(anchor: StationaryWorldAnchor): TerrainAccel.Bindings? {
        val slot = committed ?: return null
        if (slot.selfMode != requestedSelfMode) return null
        if (slot.features.isNotEmpty() && featureTextureRevision != publishedFeatureTextureRevision) return null
        return TerrainAccel.Bindings(context, slot.tlas.handle(), slot.geometryTable.handle(), 0L,
            slot.geometryTable.size(), anchor.version, slot, proxyRequests.acquire(slot.terrainCount, slot.sceneRevision))
    }

    fun invalidate(sections: TerrainSections) {
        dropCommitted(sections)
        proxyRequests.invalidate()
        poseExpander?.forgetShapes()
    }

    fun reportPressure(failure: Throwable) {
        if (!pressured) logger.warn("Acceleration memory exhausted: {}", failure.message)
        pressured = true
    }

    private fun relievePressure() {
        if (pressured) logger.info("Acceleration memory pressure cleared")
        pressured = false
    }

    private fun buildFeatures(commandBuffer: VkCommandBuffer, sections: TerrainSections, scene: FeatureScene,
        origin: Long, builds: MutableList<BlasBuild>): Boolean {
        worldFeature = null
        viewerBody = null
        try {
            worldFeature = buildFeature(commandBuffer, origin, builds) { scene.appendWorld(it) }
            viewerBody = buildFeature(commandBuffer, origin, builds) { scene.appendViewer(it) }
        } catch (failure: GpuMemoryExhaustedException) {
            reportPressure(failure)
            return true
        }
        return false
    }

    private fun stageFeatureUploads(
        commandBuffer: VkCommandBuffer, packet: FeatureBuildPacket,
        recordsHandle: Long, recordsAddress: Long, flags: Int,
        sizing: BlasSizing, targetHandle: Long, builds: MutableList<BlasBuild>,
    ) {
        val scratch = transient.allocate(sizing.scratchBytes, scratchAlignment).address
        val positions = transient.allocate(packet.vertexBytes, Float.SIZE_BYTES.toLong())
        val pose = if (packet.posePlans.isEmpty() && packet.particlePlan == null) null else {
            val expander = poseExpander ?: GpuPoseExpander(context).also { poseExpander = it }
            expander.stage(
                command = commandBuffer,
                plans = packet.posePlans,
                positionsAddress = positions.address,
                recordsAddress = recordsAddress,
                uploadTransient = { size, fill ->
                    val destination = transient.allocate(size, GpuPoseExpander.INPUT_ALIGNMENT)
                    copyUpload(commandBuffer, stageUpload(size, fill), destination.buffer.handle(), destination.offset)
                    destination.address
                },
                stageToBuffer = { target, dstOffset, size, fill ->
                    copyUpload(commandBuffer, stageUpload(size, fill), target, dstOffset)
                },
                particlePlan = packet.particlePlan,
            )
        }
        packet.writeCpuUploads(
            vertices = { offset, size, write ->
                val upload = stageUpload(size) { write(it.asFloatBuffer()) }
                copyUpload(commandBuffer, upload, positions.buffer.handle(), positions.offset + offset)
            },
            records = { offset, size, write ->
                val upload = stageUpload(size) { write(it.asIntBuffer()) }
                copyUpload(commandBuffer, upload, recordsHandle, offset)
            },
        )
        builds += BlasBuild(targetHandle, packet.geometries, positions.address, scratch, flags, pose = pose)
        frameFeatureBlases++
    }

    private fun queryFeatureSizing(geometries: List<BlasGeometry>, flags: Int): BlasSizing {
        val stackBytes = BUILD_STACK_BYTES + VkAccelerationStructureBuildSizesInfoKHR.SIZEOF + STRUCT_ALIGNMENT +
            geometries.size * (GEOMETRY_STACK_BYTES + Int.SIZE_BYTES)
        if (buildStack.size < stackBytes) buildStack = MemoryStack.create(stackBytes)
        return BlasSizer.querySizing(geometries, flags = flags, stackOverride = buildStack)
    }

    private fun featureTail(scene: FeatureScene, origin: Long, worldFeaturesVisible: Boolean,
        selfMode: SelfMode): List<FeatureInstance> {
        val tail = ArrayList<FeatureInstance>(FEATURE_INSTANCES)
        if (worldFeaturesVisible) {
            worldFeature?.let { tail += FeatureInstance(it, origin, TerrainLayout.TERRAIN_MASK) }
        }
        if (selfMode != SelfMode.HIDDEN) {
            val bodyMask = if (selfMode == SelfMode.FULL) TerrainLayout.TERRAIN_MASK else TerrainLayout.VIEWER_MASK
            viewerBody?.let { tail += FeatureInstance(it, origin, bodyMask) }
        }
        return tail
    }

    private fun buildFeature(commandBuffer: VkCommandBuffer, origin: Long, builds: MutableList<BlasBuild>,
        append: (FeatureGeometryGroups) -> Unit): DynamicBlasSlot? {
        try {
            append(featureGeometry)
            return buildFeature(commandBuffer, featureGeometry.pack(origin) ?: return null, builds)
        } finally {
            featureGeometry.clear()
        }
    }

    private fun buildFeature(commandBuffer: VkCommandBuffer, packet: FeatureBuildPacket,
        builds: MutableList<BlasBuild>): DynamicBlasSlot {
        val sizing = queryFeatureSizing(packet.geometries, DYNAMIC_BLAS_BUILD_FLAGS)
        val blasSlot = acquireFeatureSlot(sizing.storageBytes, maxOf(packet.recordBytes, TriangleRecord.BYTES.toLong()))
        stageFeatureUploads(commandBuffer, packet, blasSlot.records.handle(), blasSlot.recordsAddress,
            DYNAMIC_BLAS_BUILD_FLAGS, sizing, blasSlot.handle, builds)
        blasSlot.geometries = packet.geometries
        blasSlot.debugBounds = packet.bounds
        return blasSlot
    }

    private fun acquireFeatureSlot(storageBytes: Long, recordBytes: Long): DynamicBlasSlot {
        val completed = context.completedToken()
        val committedFeatures = committed?.features
        var best: DynamicBlasSlot? = null
        var replaceIndex = -1
        for (index in 0 until featureRing.size) {
            val candidate = featureRing[index]
            if (candidate === worldFeature || candidate === viewerBody) continue
            if (committedFeatures != null && committedFeatures.any { it.slot === candidate }) continue
            if (candidate.lastUse?.let { it > completed } == true) continue
            if (candidate.storageCapacity >= storageBytes && candidate.recordsCapacity >= recordBytes) {
                if (best == null || candidate.storageCapacity + candidate.recordsCapacity < best.storageCapacity + best.recordsCapacity) {
                    best = candidate
                }
            } else if (replaceIndex < 0) {
                replaceIndex = index
            }
        }
        if (best != null) return best
        val previous = if (replaceIndex >= 0) featureRing[replaceIndex] else null
        val nextStorage = VulkanMemory.nextPowerOfTwo(maxOf(storageBytes, previous?.storageCapacity ?: 0L, AS_STORAGE_ALIGNMENT))
        val nextRecords = VulkanMemory.nextPowerOfTwo(maxOf(recordBytes, previous?.recordsCapacity ?: 0L, TriangleRecord.DEVICE_ALIGNMENT))
        val created = createFeatureSlot(nextStorage, nextRecords)
        if (replaceIndex >= 0) featureRing.set(replaceIndex, created).close() else featureRing.add(created)
        return created
    }

    private fun createFeatureSlot(storageBytes: Long, recordBytes: Long): DynamicBlasSlot {
        val storage = DeviceBuffer.createDeviceLocal(device, storageBytes, blasUsage, deviceAddress = true)
        val acceleration = try {
            AccelerationStructure.create(device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
        } catch (failure: Throwable) {
            storage.close()
            throw failure
        }
        val records = try {
            DeviceBuffer.createDeviceLocal(device, recordBytes, recordUsage, deviceAddress = true)
        } catch (failure: Throwable) {
            acceleration.close()
            storage.close()
            throw failure
        }
        return DynamicBlasSlot(storageBytes, storage, acceleration, recordBytes, records, records.deviceAddress(device))
    }

    private fun buildBlases(commandBuffer: VkCommandBuffer, sections: TerrainSections,
        ready: List<Pair<TerrainSections.Section, SectionBuildPacket>>, features: FeatureScene?, origin: Long): Boolean {
        val builds = ArrayList<BlasBuild>(ready.size)
        val terrainBuilds = ArrayList<TerrainBuild>(ready.size)
        var exhausted = false
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_UPLOAD).use {
            if (features != null) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_FEATURES).use {
                exhausted = buildFeatures(commandBuffer, sections, features, origin, builds)
            }
            for ((section, packet) in ready) {
                if (packet.empty) {
                    sections.land(section, null, packet)
                    continue
                }
                try {
                    val build = prepare(commandBuffer, section, packet)
                    terrainBuilds.add(build)
                    builds.add(build.input)
                } catch (failure: GpuMemoryExhaustedException) {
                    sections.demote(section)
                    reportPressure(failure)
                    exhausted = true
                    break
                }
            }
        }
        if (!exhausted) relievePressure()
        if (builds.isEmpty()) return false
        frameBlases += builds.size
        frameTerrainBlases += terrainBuilds.size
        GpuBarriers.afterTransfer(commandBuffer)
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS).use {
            var dispatchedPose = false
            for (build in builds) build.pose?.let { dispatch ->
                requireNotNull(poseExpander).record(commandBuffer, dispatch)
                dispatchedPose = true
            }
            if (dispatchedPose) requireNotNull(poseExpander).afterDispatches(commandBuffer)
            if (terrainBuilds.isNotEmpty()) {
                OpacityMicromap.recordBatch(commandBuffer, terrainBuilds.mapNotNull { it.input.opacity })
            }
            recordBuilds(commandBuffer, builds)
        }
        GpuBarriers.afterAccelerationStructureBuild(commandBuffer)
        if (terrainBuilds.isNotEmpty()) recordedCompaction = recordCompactedSizes(commandBuffer, terrainBuilds)
        for (build in terrainBuilds) {
            val section = build.blas.section
            if (section.blas == null) firstBuilds++ else rebuilds++
            sections.land(section, build.blas, build.packet)
        }
        return terrainBuilds.isNotEmpty()
    }

    private fun prepare(commandBuffer: VkCommandBuffer, section: TerrainSections.Section, packet: SectionBuildPacket): TerrainBuild {
        val prepared = packet.prepared
        val attrs = packet.attrs
        val owned = ArrayList<AutoCloseable>()
        try {
            val micromap = if (!BlasSizer.micromapsEnabled || packet.opacity.indices.isEmpty()) null
                else OpacityMicromap.create(device, packet.opacity).also(owned::add)
            val sizing = if (micromap == null) packet.sizing
                else BlasSizer.querySizing(prepared.geometries, packet.opacity, micromap.handle)
            val recordBytes = attrs.size * Int.SIZE_BYTES.toLong()
            val records = recordsPool.allocate(maxOf(recordBytes, TriangleRecord.BYTES.toLong()),
                TriangleRecord.DEVICE_ALIGNMENT).also(owned::add)
            val storage = uncompactedPool.allocate(sizing.storageBytes, AS_STORAGE_ALIGNMENT).also(owned::add)
            val acceleration = AccelerationStructure.create(device, storage.buffer,
                AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).also(owned::add)
            val scratch = transient.allocate(sizing.scratchBytes, scratchAlignment).address
            val positions = transient.allocate(prepared.vertices.size * Float.SIZE_BYTES.toLong(), Float.SIZE_BYTES.toLong())
            val recordUpload = stageUpload(recordBytes) { it.asIntBuffer().put(attrs) }
            val positionUpload = stageUpload(positions.size) { it.asFloatBuffer().put(prepared.vertices) }
            val opacity = micromap?.stage(packet.opacity, scratch) { size, fill ->
                val destination = transient.allocate(size, OpacityMicromapData.ALIGNMENT)
                copyUpload(commandBuffer, stageUpload(size, fill), destination.buffer.handle(), destination.offset)
                destination.address
            }
            copyUpload(commandBuffer, recordUpload, records.handle, 0L)
            copyUpload(commandBuffer, positionUpload, positions.buffer.handle(), positions.offset)
            val blas = TerrainBlas(section, acceleration, storage, records, micromap, prepared.geometries,
                packet.glass, packet.debugBounds, blases::remove)
            blases += blas
            return TerrainBuild(blas, packet, BlasBuild(blas.handle, blas.geometries, positions.address, scratch,
                TERRAIN_BLAS_BUILD_FLAGS, opacity))
        } catch (failure: Throwable) {
            owned.asReversed().forEach(AutoCloseable::close)
            throw failure
        }
    }

    private fun recordBuilds(commandBuffer: VkCommandBuffer, builds: List<BlasBuild>) {
        for (start in builds.indices step BLAS_BUILD_BATCH_SIZE) {
            recordBuildBatch(commandBuffer, builds.subList(start, minOf(start + BLAS_BUILD_BATCH_SIZE, builds.size)))
        }
    }

    private fun recordBuildBatch(commandBuffer: VkCommandBuffer, builds: List<BlasBuild>) {
        val stackBytes = builds.sumOf { BUILD_STACK_BYTES + it.geometries.size * GEOMETRY_STACK_BYTES }
        if (buildStack.size < stackBytes) buildStack = MemoryStack.create(stackBytes)
        buildStack.push().use { stack ->
            val infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(builds.size, stack)
            val ranges = stack.mallocPointer(builds.size)
            for ((index, build) in builds.withIndex()) {
                val layout = build.geometries
                val geometries = VkAccelerationStructureGeometryKHR.calloc(layout.size, stack)
                val buildRanges = VkAccelerationStructureBuildRangeInfoKHR.calloc(layout.size, stack)
                val opacity = build.opacity
                var vertexBase = 0
                for ((geometry, info) in layout.withIndex()) {
                    val vertices = info.triangleCount * TerrainLayout.VERTICES_PER_TRIANGLE
                    fillTriangleGeom(stack, geometries[geometry], build.positions + vertexBase * TerrainLayout.VERTEX_BYTES,
                        vertices - 1, opaque = info.opaque)
                    if (opacity != null) {
                        val indexOffset = vertexBase / TerrainLayout.VERTICES_PER_TRIANGLE * Int.SIZE_BYTES.toLong()
                        attachOpacityMicromap(stack, geometries[geometry].geometry().triangles(), opacity.data, geometry,
                            opacity.handle, opacity.indicesAddress + indexOffset)
                    }
                    buildRanges[geometry].primitiveCount(info.triangleCount)
                    vertexBase += vertices
                }
                infos[index].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                    .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                    .flags(build.flags)
                    .mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                    .geometryCount(layout.size)
                    .pGeometries(geometries)
                    .dstAccelerationStructure(build.handle)
                    .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(build.scratch))
                ranges.put(index, buildRanges.address())
            }
            AS.vkCmdBuildAccelerationStructuresKHR(commandBuffer, infos, ranges)
        }
    }

    private fun recordCompactedSizes(commandBuffer: VkCommandBuffer, builds: List<TerrainBuild>): CompactionBatch {
        val entries = builds.map { it.blas.section to it.blas }
        return MemoryStack.stackPush().use { stack ->
            val handles = stack.mallocLong(builds.size)
            for ((index, build) in builds.withIndex()) handles.put(index, build.blas.handle)
            val queries = acquireCompactionQueries(builds.size, stack)
            VK10.vkCmdResetQueryPool(commandBuffer, queries.handle, 0, builds.size)
            AS.vkCmdWriteAccelerationStructuresPropertiesKHR(commandBuffer, handles,
                AS.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR, queries.handle, 0)
            CompactionBatch(queries, entries)
        }
    }

    private fun acquireCompactionQueries(count: Int, stack: MemoryStack): CompactionQueryPool {
        var replace = -1
        for ((index, queries) in compactionQueryPools.withIndex()) {
            if (!queries.available) continue
            if (queries.capacity >= count) {
                queries.available = false
                return queries
            }
            if (replace < 0) replace = index
        }
        val capacity = Mth.smallestEncompassingPowerOfTwo(count)
        val info = VkQueryPoolCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
            .queryType(AS.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR).queryCount(capacity)
        val output = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateQueryPool(device, info, null, output), "vkCreateQueryPool")
        val queries = CompactionQueryPool(output[0], capacity)
        if (replace < 0) compactionQueryPools.add(queries)
        else VK10.vkDestroyQueryPool(device, compactionQueryPools.set(replace, queries).handle, null)
        return queries
    }

    private fun compact(commandBuffer: VkCommandBuffer, sections: TerrainSections) {
        if (compactions.isEmpty()) return
        val completed = context.completedToken()
        var copied = false
        var exhausted = false
        while (compactions.firstOrNull()?.let { it.token <= completed } == true) {
            val batch = compactions.removeFirst()
            val sizes = LongArray(batch.builds.size)
            try {
                VulkanMemory.checkVk(VK10.vkGetQueryPoolResults(device, batch.queries.handle, 0, sizes.size, sizes,
                    Long.SIZE_BYTES.toLong(), VK10.VK_QUERY_RESULT_64_BIT), "vkGetQueryPoolResults")
            } finally {
                batch.queries.available = true
            }
            if (exhausted) continue
            for ((index, entry) in batch.builds.withIndex()) {
                val (section, blas) = entry
                val size = sizes[index]
                if (sections.section(section.key) !== section || section.blas !== blas || size <= 0L || size >= blas.storageBytes) continue
                val compacted = try {
                    copyCompacted(commandBuffer, blas, size)
                } catch (_: GpuMemoryExhaustedException) {
                    exhausted = true
                    break
                }
                compactedBytesSaved += blas.storageBytes - size
                blases += compacted
                sections.replaceBlas(section, compacted)
                copied = true
            }
        }
        if (copied) GpuBarriers.afterAccelerationStructureBuild(commandBuffer)
    }

    private fun copyCompacted(commandBuffer: VkCommandBuffer, source: TerrainBlas, size: Long): TerrainBlas {
        val storage = blasPool.allocate(size, AS_STORAGE_ALIGNMENT)
        val acceleration = try {
            AccelerationStructure.create(device, storage.buffer, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
        } catch (failure: Throwable) {
            storage.close()
            throw failure
        }
        MemoryStack.stackPush().use { stack ->
            AS.vkCmdCopyAccelerationStructureKHR(commandBuffer, VkCopyAccelerationStructureInfoKHR.calloc(stack)
                .sType(AS.VK_STRUCTURE_TYPE_COPY_ACCELERATION_STRUCTURE_INFO_KHR)
                .src(source.handle).dst(acceleration.handle())
                .mode(AS.VK_COPY_ACCELERATION_STRUCTURE_MODE_COMPACT_KHR))
        }
        return source.moveInto(acceleration, storage)
    }

    private fun writeTlas(commandBuffer: VkCommandBuffer, sections: TerrainSections, anchor: StationaryWorldAnchor,
        proxyAddress: Long, slot: TerrainAccel.TlasSlot, features: List<FeatureInstance>,
        updateSourceTlas: Long = VK10.VK_NULL_HANDLE) {
        val terrainCount = sections.instanceCount
        val count = terrainCount + features.size
        val origin = SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ)
        val rewriteTerrain = slot.needsFullInit || slot.origin != origin
        if (!sections.changed.isEmpty) for (target in ring) {
            if (!target.needsFullInit) target.dirtySlots.or(sections.changed)
        }
        slot.metadataBytes = 0L
        val firstDirty = slot.dirtySlots.nextSetBit(0)
        val writesTerrain = terrainCount > 0 && (rewriteTerrain || firstDirty in 0 until terrainCount)
        if (writesTerrain || features.isNotEmpty()) {
            LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
                slot.metadataBytes = writeTlasMetadata(commandBuffer, sections, anchor, proxyAddress, slot, rewriteTerrain, features)
            }
        }
        frameTlasMetadataBytes += slot.metadataBytes
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_TLAS).use {
            MemoryStack.stackPush().use { stack ->
                val geometry = tlasGeometry(stack)
                geometry[0].geometry().instances().data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(slot.instancesAddress))
                val mode = if (updateSourceTlas != VK10.VK_NULL_HANDLE) AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR
                    else AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR
                val info = tlasBuildInfo(stack, geometry, mode, updateSourceTlas)
                    .dstAccelerationStructure(slot.tlas.handle())
                    .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(slot.scratchAddress))
                val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                range[0].primitiveCount(count)
                AS.vkCmdBuildAccelerationStructuresKHR(commandBuffer, info, stack.pointers(range.address()))
            }
            GpuBarriers.afterAccelerationStructureBuild(commandBuffer)
        }
        slot.count = count
        slot.terrainCount = terrainCount
    }

    private inline fun forEachTerrainRun(slot: TerrainAccel.TlasSlot, terrainCount: Int, full: Boolean,
        visit: (first: Int, end: Int) -> Unit) {
        if (terrainCount == 0) return
        if (full) {
            visit(0, terrainCount)
            return
        }
        val dirty = slot.dirtySlots
        var first = dirty.nextSetBit(0)
        while (first in 0 until terrainCount) {
            val end = minOf(dirty.nextClearBit(first), terrainCount)
            visit(first, end)
            first = dirty.nextSetBit(end)
        }
    }

    private fun writeTlasMetadata(commandBuffer: VkCommandBuffer, sections: TerrainSections, anchor: StationaryWorldAnchor,
        proxyAddress: Long, slot: TerrainAccel.TlasSlot, rewriteTerrain: Boolean, features: List<FeatureInstance>): Long {
        val terrainCount = sections.instanceCount
        var terrainWrites = 0
        var copyCount = 0
        forEachTerrainRun(slot, terrainCount, rewriteTerrain) { first, end ->
            terrainWrites += end - first
            copyCount++
        }
        if (features.isNotEmpty()) copyCount++
        val instanceCount = terrainWrites + features.size
        val instances = staging.allocate(instanceCount * TerrainLayout.INSTANCE_BYTES, Long.SIZE_BYTES.toLong())
        beforeTlasMetadataAllocation?.invoke()
        val table = staging.allocate(instanceCount * TerrainLayout.TERRAIN_GEOMETRY_BYTES, Long.SIZE_BYTES.toLong())
        val stackBytes = 2 * (copyCount * VkBufferCopy.SIZEOF + VkBufferCopy.ALIGNOF) +
            VkAccelerationStructureInstanceKHR.SIZEOF + VkAccelerationStructureInstanceKHR.ALIGNOF
        if (buildStack.size < stackBytes) buildStack = MemoryStack.create(stackBytes)
        buildStack.push().use { stack ->
            val instanceCopies = VkBufferCopy.malloc(copyCount, stack)
            val tableCopies = VkBufferCopy.malloc(copyCount, stack)
            val writer = TlasInstanceWriter(stack, anchor)
            var copy = 0
            var staged = 0
            forEachTerrainRun(slot, terrainCount, rewriteTerrain) { first, end ->
                val length = end - first
                instanceCopies[copy].srcOffset(instances.offset + staged * TerrainLayout.INSTANCE_BYTES)
                    .dstOffset(first * TerrainLayout.INSTANCE_BYTES).size(length * TerrainLayout.INSTANCE_BYTES)
                tableCopies[copy].srcOffset(table.offset + staged * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    .dstOffset(first * TerrainLayout.TERRAIN_GEOMETRY_BYTES).size(length * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                for (index in first until end) {
                    writeTerrainMetadata(sections, writer, proxyAddress, index,
                        instances.address + staged * TerrainLayout.INSTANCE_BYTES,
                        table.address + staged * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    staged++
                }
                copy++
            }
            if (features.isNotEmpty()) {
                instanceCopies[copy].srcOffset(instances.offset + staged * TerrainLayout.INSTANCE_BYTES)
                    .dstOffset(terrainCount * TerrainLayout.INSTANCE_BYTES).size(features.size * TerrainLayout.INSTANCE_BYTES)
                tableCopies[copy].srcOffset(table.offset + staged * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    .dstOffset(terrainCount * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    .size(features.size * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                for ((index, feature) in features.withIndex()) {
                    writeInstanceMetadata(writer, feature.key, feature.geometries, feature.recordsAddress,
                        feature.address, TerrainLayout.terrainGeometryIndex(terrainCount + index), feature.mask,
                        instances.address + staged * TerrainLayout.INSTANCE_BYTES,
                        table.address + staged * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    staged++
                }
            }
            VK10.vkCmdCopyBuffer(commandBuffer, instances.buffer.handle(), slot.instances.handle(), instanceCopies)
            VK10.vkCmdCopyBuffer(commandBuffer, table.buffer.handle(), slot.geometryTable.handle(), tableCopies)
        }
        GpuBarriers.afterTransfer(commandBuffer)
        return instances.size + table.size
    }

    private fun writeTerrainMetadata(sections: TerrainSections, writer: TlasInstanceWriter, proxyAddress: Long,
        index: Int, instanceAddress: Long, tableAddress: Long) {
        val section = requireNotNull(sections.slot(index))
        val blas = section.blas
        val mask = when {
            blas == null -> TerrainLayout.PROXY_MASK
            blas.glass -> TerrainLayout.TERRAIN_MASK or TerrainLayout.GLASS_MASK
            else -> TerrainLayout.TERRAIN_MASK
        }
        writeInstanceMetadata(writer, section.key, blas?.geometries, blas?.recordsAddress ?: 0L,
            blas?.address ?: proxyAddress, TerrainLayout.terrainGeometryIndex(index), mask, instanceAddress, tableAddress,
            section.lightBase)
    }

    private fun writeInstanceMetadata(writer: TlasInstanceWriter, key: Long, geometries: List<BlasGeometry>?,
        recordsAddress: Long, blasAddress: Long, geometryIndex: Int, mask: Int, instanceAddress: Long, tableAddress: Long,
        lightBase: Int = 0) {
        writer.write(instanceAddress, key, blasAddress, geometryIndex, mask)
        val count = geometries?.size ?: 0
        check(count <= TerrainLayout.TERRAIN_GEOMETRIES_PER_SLOT)
        if (geometries != null) writeGeometryRecords(tableAddress, recordsAddress, geometries, lightBase)
        val used = count * TerrainLayout.GEOMETRY_RECORD_BYTES
        if (used < TerrainLayout.TERRAIN_GEOMETRY_BYTES) {
            MemoryUtil.memSet(tableAddress + used, 0, TerrainLayout.TERRAIN_GEOMETRY_BYTES - used)
        }
    }

    private fun commit(sections: TerrainSections, slot: TerrainAccel.TlasSlot, origin: Long, token: GpuCompletionToken,
        retryingPublication: Boolean) {
        val previous = committed
        if (retryingPublication || previous?.sceneRevision != sections.sceneRevision || frameFeatureBlases > 0 ||
            previous.features.size != slot.features.size || previous.worldFeaturesVisible != slot.worldFeaturesVisible ||
            previous.selfMode != slot.selfMode) {
            visualRevision++
        }
        sections.changed.clear()
        slot.origin = origin
        slot.sceneRevision = sections.sceneRevision
        slot.needsFullInit = false
        slot.dirtySlots.clear()
        committed = slot
        publishedFeatureTextureRevision = featureTextureRevision
        publicationPending = false
        retire(sections, token)
        HardwarePathTracer.sectionsChanged(sections.takeLandedEdits())
    }

    private fun dropCommitted(sections: TerrainSections) {
        val token = context.lastSubmittedToken()
        committed = null
        publicationPending = false
        for (slot in ring) {
            slot.needsFullInit = true
            slot.dirtySlots.clear()
        }
        retire(sections, token)
        sections.changed.clear()
        HardwarePathTracer.sectionsChanged(sections.takeLandedEdits())
    }

    private fun retire(sections: TerrainSections, token: GpuCompletionToken) {
        for (blas in sections.retired) context.retire(token) { blas.close() }
        sections.retired.clear()
    }

    private fun acquireSlot(capacity: Int, origin: Long): TerrainAccel.TlasSlot {
        val completed = context.completedToken()
        var index = -1
        var reusable: TerrainAccel.TlasSlot? = null
        for ((candidateIndex, candidate) in ring.withIndex()) {
            if (candidate === committed || candidate.lastUse?.let { it > completed } == true) continue
            if (candidate.capacity >= capacity) {
                if (!candidate.needsFullInit && candidate.origin == origin) return candidate
                if (reusable == null) reusable = candidate
            } else if (index < 0) index = candidateIndex
        }
        if (reusable != null) return reusable
        val previous = if (index >= 0) ring[index] else null
        val slot = createSlot(maxOf(capacity, previous?.capacity ?: 0))
        if (index >= 0) ring.set(index, slot).close() else ring += slot
        return slot
    }

    private fun createSlot(capacity: Int): TerrainAccel.TlasSlot {
        val geometryCapacity = capacity.toLong() * TerrainLayout.TERRAIN_GEOMETRIES_PER_SLOT
        check(geometryCapacity <= TerrainLayout.INSTANCE_CUSTOM_INDEX_COUNT) {
            "Terrain geometry table exceeds the Vulkan instance custom index range"
        }
        val sizing = MemoryStack.stackPush().use { stack ->
            val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
            AS.vkGetAccelerationStructureBuildSizesKHR(device, AS.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                tlasBuildInfo(stack, tlasGeometry(stack))[0], stack.ints(capacity), sizes)
            BlasSizing(maxOf(sizes.buildScratchSize(), sizes.updateScratchSize()), sizes.accelerationStructureSize())
        }
        val owned = ArrayList<AutoCloseable>()
        try {
            val storage = DeviceBuffer.createDeviceLocal(device, sizing.storageBytes,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true).also(owned::add)
            val tlas = AccelerationStructure.create(device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .also(owned::add)
            val instances = DeviceBuffer.createDeviceLocal(device, capacity * TerrainLayout.INSTANCE_BYTES,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true).also(owned::add)
            val table = DeviceBuffer.createDeviceLocal(device, geometryCapacity * TerrainLayout.GEOMETRY_RECORD_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false).also(owned::add)
            val scratch = DeviceBuffer.createDeviceLocal(device, sizing.scratchBytes + scratchAlignment,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true).also(owned::add)
            return TerrainAccel.TlasSlot(
                capacity, storage, tlas, instances, instances.deviceAddress(device), table, scratch,
                VulkanMemory.alignUp(scratch.deviceAddress(device), scratchAlignment),
            )
        } catch (failure: Throwable) {
            owned.asReversed().forEach(AutoCloseable::close)
            throw failure
        }
    }

    private fun tlasGeometry(stack: MemoryStack): VkAccelerationStructureGeometryKHR.Buffer =
        VkAccelerationStructureGeometryKHR.calloc(1, stack).also {
            it[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR).geometryType(AS.VK_GEOMETRY_TYPE_INSTANCES_KHR)
            it[0].geometry().instances().sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
                .arrayOfPointers(false)
        }

    private fun tlasBuildInfo(
        stack: MemoryStack,
        geometry: VkAccelerationStructureGeometryKHR.Buffer,
        mode: Int = AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR,
        srcAccelerationStructure: Long = VK10.VK_NULL_HANDLE,
    ) = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack).also {
        it[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
            .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
            .flags(TLAS_BUILD_FLAGS)
            .mode(mode)
            .srcAccelerationStructure(srcAccelerationStructure)
            .geometryCount(1).pGeometries(geometry)
    }

    private class TlasInstanceWriter(stack: MemoryStack, private val anchor: StationaryWorldAnchor) {
        private val instance = VkAccelerationStructureInstanceKHR.calloc(stack)
        private val transform = instance.transform()

        init {
            for (row in 0 until AXES) transform.matrix(row * TRANSFORM_COLUMNS + row, 1f)
        }

        fun write(address: Long, key: Long, blasAddress: Long, geometryIndex: Int, mask: Int) {
            transform.matrix(AXES, (SectionPos.sectionToBlockCoord(SectionPos.x(key)) - anchor.blockX).toFloat())
            transform.matrix(TRANSFORM_COLUMNS + AXES,
                (SectionPos.sectionToBlockCoord(SectionPos.y(key)) - anchor.blockY).toFloat())
            transform.matrix(2 * TRANSFORM_COLUMNS + AXES,
                (SectionPos.sectionToBlockCoord(SectionPos.z(key)) - anchor.blockZ).toFloat())
            instance.instanceCustomIndex(geometryIndex).mask(mask).accelerationStructureReference(blasAddress)
            MemoryUtil.memCopy(instance.address(), address, TerrainLayout.INSTANCE_BYTES)
        }
    }

    private fun writeGeometryRecords(address: Long, baseAddress: Long, geometries: List<BlasGeometry>, lightBase: Int) {
        var recordsAddress = baseAddress
        for (index in geometries.indices) {
            val geometry = geometries[index]
            val record = address + index * TerrainLayout.GEOMETRY_RECORD_BYTES
            MemoryUtil.memPutLong(record + TerrainLayout.GEOMETRY_TRIANGLES_OFFSET, recordsAddress)
            MemoryUtil.memPutInt(record + TerrainLayout.GEOMETRY_TEXTURE_INDEX_OFFSET, geometry.textureIndex)
            MemoryUtil.memPutInt(record + TerrainLayout.GEOMETRY_LIGHT_BASE_OFFSET, lightBase)
            MemoryUtil.memPutInt(record + TerrainLayout.GEOMETRY_QUAD_COUNT_OFFSET, geometry.quadCount)
            MemoryUtil.memPutInt(record + TerrainLayout.GEOMETRY_FLAGS_OFFSET, geometry.flags)
            recordsAddress += geometry.recordBytes
        }
    }

    private fun stageUpload(size: Long, fill: (ByteBuffer) -> Unit): FrameArena.Range {
        val source = staging.allocate(size, Int.SIZE_BYTES.toLong())
        frameStagedBytes += size
        fill(MemoryUtil.memByteBuffer(source.address, size.toInt()).order(ByteOrder.LITTLE_ENDIAN))
        return source
    }

    private fun copyUpload(commandBuffer: VkCommandBuffer, source: FrameArena.Range, destination: Long, offset: Long) {
        MemoryStack.stackPush().use { stack ->
            val copy = VkBufferCopy.calloc(1, stack)
            copy[0].srcOffset(source.offset).dstOffset(offset).size(source.size)
            VK10.vkCmdCopyBuffer(commandBuffer, source.buffer.handle(), destination, copy)
        }
    }

    override fun close() {
        compactionQueryPools.forEach { VK10.vkDestroyQueryPool(device, it.handle, null) }
        compactionQueryPools.clear()
        compactions.clear()
        recordedCompaction = null
        proxyRequests.close()
        poseExpander?.close()
        proxyBlas?.close()
        proxyBlas = null
        committed = null
        ring.forEach(TerrainAccel.TlasSlot::close)
        ring.clear()
        worldFeature = null
        viewerBody = null
        featureRing.forEach(DynamicBlasSlot::close)
        featureRing.clear()
        blases.toList().forEach(TerrainBlas::close)
        val completed = context.completedToken()
        transient.reclaim(completed)
        staging.reclaim(completed)
        transient.close()
        staging.close()
        recordsPool.close()
        blasPool.close()
        uncompactedPool.close()
        BlasSizer.clear()
    }

    private companion object {
        const val TLAS_BUILD_FLAGS = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
            AS.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR
        const val AS_STORAGE_ALIGNMENT = 256L
        const val STRUCT_ALIGNMENT = Long.SIZE_BYTES
        const val AXES = 3
        const val TRANSFORM_COLUMNS = AXES + 1
        const val FEATURE_INSTANCES = 2

        // The LWJGL stack overflow in docs/dynamic-objects.md §1 was measured with hundreds of builds in one call.
        const val BLAS_BUILD_BATCH_SIZE = 32
        val BUILD_STACK_BYTES = listOf(VkAccelerationStructureBuildGeometryInfoKHR.SIZEOF, VkDeviceOrHostAddressKHR.SIZEOF,
            Long.SIZE_BYTES).sumOf { it + STRUCT_ALIGNMENT }
        val GEOMETRY_STACK_BYTES = listOf(
            VkAccelerationStructureGeometryKHR.SIZEOF, VkAccelerationStructureBuildRangeInfoKHR.SIZEOF,
            VkAccelerationStructureGeometryTrianglesDataKHR.SIZEOF, VkDeviceOrHostAddressConstKHR.SIZEOF,
            VkAccelerationStructureTrianglesOpacityMicromapEXT.SIZEOF, VkMicromapUsageEXT.SIZEOF,
        ).sumOf { it + STRUCT_ALIGNMENT }
    }
}

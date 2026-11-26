package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.debug.AccelCaptureStats
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.debug.MemoryLog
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
import java.util.concurrent.TimeUnit
import kotlin.collections.ArrayDeque
import kotlin.collections.ArrayList
import kotlin.collections.HashMap
import kotlin.collections.HashSet
import kotlin.collections.List
import kotlin.collections.asReversed
import kotlin.collections.count
import kotlin.collections.emptyList
import kotlin.collections.forEach
import kotlin.collections.indexOfFirst
import kotlin.collections.indices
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
    const val GEOMETRIES_PER_SLOT = 2
    const val GEOMETRY_RECORD_BYTES = 24L
    const val GEOMETRY_TRIANGLES_OFFSET = 0L
    const val GEOMETRY_QUAD_COUNT_OFFSET = 16L
    const val VERTICES_PER_TRIANGLE = 3
    const val VERTEX_BYTES = 3L * Float.SIZE_BYTES
    const val SLOT_GEOMETRY_BYTES = GEOMETRIES_PER_SLOT * GEOMETRY_RECORD_BYTES
    const val TERRAIN_MASK = 0x1F
    const val PROXY_MASK = 0x20
    const val GLASS_MASK = 0x40
    val INSTANCE_BYTES = VkAccelerationStructureInstanceKHR.SIZEOF.toLong()
}

internal class TerrainBlas(
    val section: TerrainSections.Section,
    private var acceleration: AccelerationStructure,
    val storage: GpuBufferPool.Slice,
    val records: GpuBufferPool.Slice,
    private val micromap: OpacityMicromap?,
    val geometryCounts: IntArray,
    val firstGeometryQuadCount: Int,
    val secondGeometryQuadCount: Int,
    val glass: Boolean,
    val debugBounds: AccelDebugBlas,
    private val onClose: (TerrainBlas, Boolean) -> Unit,
) : AutoCloseable {
    val handle: Long get() = acceleration.handle()
    val address: Long get() = acceleration.deviceAddress()
    val recordsAddress: Long
        get() {
            val address = records.deviceAddress()
            check(address % TriangleRecord.DEVICE_ALIGNMENT == 0L) { "Misaligned terrain record address: $address" }
            return address
        }
    val micromapHandle: Long get() = micromap?.handle ?: 0L
    val storageBytes: Long get() = storage.size
    private var closed = false
    private var ownsGeometry = true

    fun swapAcceleration(replacement: AccelerationStructure): AccelerationStructure {
        val previous = acceleration
        acceleration = replacement
        return previous
    }

    /** A BLAS on [compacted] that takes over this one's triangle records and micromap; this one keeps only its storage. */
    fun moveInto(compacted: AccelerationStructure, compactedStorage: GpuBufferPool.Slice): TerrainBlas {
        check(ownsGeometry && !closed) { "terrain BLAS geometry already moved" }
        ownsGeometry = false
        return TerrainBlas(section, compacted, compactedStorage, records, micromap, geometryCounts,
            firstGeometryQuadCount, secondGeometryQuadCount, glass, debugBounds, onClose)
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
        onClose(this, ownsGeometry)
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

    fun beginFrame(sections: TerrainSections): Boolean {
        if (!HardwareRaySupport.available()) return false
        val active = gpu ?: createGpu() ?: return false
        active.beginFrame(sections)
        return true
    }

    fun frame(sections: TerrainSections, camera: Vec3, renderDistanceBlocks: Int) {
        val active = requireNotNull(gpu)
        val anchor = committedAnchor?.select(camera.x, camera.y, camera.z, renderDistanceBlocks)
            ?: StationaryWorldAnchor.at(camera.x, camera.y, camera.z)
        try {
            committedAnchor = if (active.update(sections, anchor, camera)) anchor else null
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
            blases += section.blas?.debugBounds ?: if (section.state == SectionState.EMPTY) continue else
                computeSectionDebugBounds(SectionPos.x(section.key), SectionPos.y(section.key), SectionPos.z(section.key), 0)
                    .copy(proxy = true)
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
        internal val dirty = BitSet()
        internal var origin = Long.MIN_VALUE
        internal var count = 0
        internal var sceneRevision = 0L
        internal var lastUse: GpuCompletionToken? = null
            private set

        internal fun markUsed(token: GpuCompletionToken) {
            if (lastUse?.let { it < token } != false) lastUse = token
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

private class CompactionBatch(val queryPool: Long, val builds: List<Pair<TerrainSections.Section, TerrainBlas>>) {
    lateinit var token: GpuCompletionToken
}

private class BlasBuild(val section: TerrainSections.Section, val blas: TerrainBlas, val packet: SectionBuildPacket,
    val positions: Long, val scratch: Long, val opacityIndices: Long)

internal class TerrainGpu(private val context: VulkanContext) : AutoCloseable {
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
    private var frameStagedBytes = 0L
    private var frameGrownBytes = 0L
    private var firstBuilds = 0L
    private var rebuilds = 0L
    private val recordsPool = GpuBufferPool(device, recordUsage, TriangleRecord.DEVICE_ALIGNMENT, "lumina-terrain-records")
    private val blasPool = GpuBufferPool(device, blasUsage, AS_STORAGE_ALIGNMENT, "lumina-terrain-blas")
    private val uncompactedPool = GpuBufferPool(device, blasUsage, AS_STORAGE_ALIGNMENT, "lumina-terrain-uncompacted")
    private val ownerByRecordSlice = HashMap<GpuBufferPool.Slice, TerrainBlas>()
    private val ownerByBlasSlice = HashMap<GpuBufferPool.Slice, TerrainBlas>()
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
    private val compactions = ArrayDeque<CompactionBatch>()
    private var recordedCompaction: CompactionBatch? = null
    private var compactedBytesSaved = 0L
    private var pressured = false
    var committed: TerrainAccel.TlasSlot? = null
        private set

    fun beginFrame(sections: TerrainSections) {
        val completed = context.completedToken()
        transient.reclaim(completed)
        staging.reclaim(completed)
        recordsPool.finishCompletedDefragPass(completed)
        blasPool.finishCompletedDefragPass(completed)
        sections.refreshLandedFrontier()
        proxyRequests.poll(sections::requestHit)
    }

    /** Commits the active terrain around [anchor], including an empty TLAS when a loaded area has no geometry. */
    fun update(sections: TerrainSections, anchor: StationaryWorldAnchor, camera: Vec3): Boolean {
        val ready = if (lastBlasBatch?.let(context::isComplete) == false) emptyList()
            else sections.readySections(camera)
        if (!sections.hasLoadedColumns && sections.instanceCount == 0 && ready.isEmpty() && committed == null) {
            dropCommitted(sections)
            return false
        }
        val origin = SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ)
        val compactable = takeCompletedCompactions()
        val defragPending = recordsPool.canStepDefrag() || blasPool.canStepDefrag()
        if (ready.isEmpty() && compactable.isEmpty() && !defragPending && sections.changed.isEmpty && committed?.origin == origin) {
            return true
        }
        val capacity = sections.instanceCount + ready.count { it.slot < 0 && it.ready?.empty == false }
        val slot = acquireSlot(Mth.smallestEncompassingPowerOfTwo(maxOf(1, capacity)))
        val commandBuffer = context.allocateRecordingCommandBuffer()
        var built = false
        val recorded = runCatching {
            LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL).use {
                val proxy = proxyBlas ?: ProxyAabbBlas.record(context, commandBuffer).also { proxyBlas = it }
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS).use {
                    compact(commandBuffer, sections, compactable)
                    built = buildBlases(commandBuffer, sections, ready)
                    defragment(commandBuffer, sections)
                }
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TLAS).use {
                    writeTlas(commandBuffer, sections, anchor, proxy.address, slot)
                }
            }
        }
        val token = context.enqueueOnEngineEncoder(commandBuffer)
        transient.seal(token)
        staging.seal(token)
        recordsPool.markDefragSubmitted(token)
        blasPool.markDefragSubmitted(token)
        slot.markUsed(token)
        if (built) lastBlasBatch = token
        recordedCompaction?.let {
            it.token = token
            compactions.addLast(it)
        }
        recordedCompaction = null
        LuminaFrameProfiler.recordAccel(AccelCaptureStats(frameBlases, frameStagedBytes, frameGrownBytes))
        frameBlases = 0
        frameStagedBytes = 0L
        frameGrownBytes = 0L
        recorded.getOrThrow()
        commit(sections, slot, origin, token)
        return true
    }

    private fun timedGrowth(arena: String, create: (Long) -> DeviceBuffer): (Long) -> DeviceBuffer = { bytes ->
        val start = System.nanoTime()
        val buffer = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_GROW).use { create(bytes) }
        frameGrownBytes += bytes
        logger.info("Terrain {} arena grew by {} bytes in {} us at frame {}", arena, bytes,
            TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start), LuminaFrameProfiler.currentFrameId())
        MemoryLog.mark("terrain.$arena.grew")
        buffer
    }

    fun memorySummary(): String =
        "terrain records ${recordsPool.liveBytes() shr 20}/${recordsPool.reservedBytes() shr 20} MiB " +
            "(${recordsPool.blockCount()} blocks, defrag freed ${recordsPool.defragBlocksFreed} blocks / moved ${recordsPool.defragBytesMoved shr 20} MiB), " +
            "blas ${blasPool.liveBytes() shr 20}/${blasPool.reservedBytes() shr 20} MiB " +
            "(${blasPool.blockCount()} blocks, defrag freed ${blasPool.defragBlocksFreed} blocks / moved ${blasPool.defragBytesMoved shr 20} MiB), " +
            "uncompacted ${uncompactedPool.liveBytes() shr 20}/${uncompactedPool.reservedBytes() shr 20} MiB (${uncompactedPool.blockCount()} blocks), " +
            "blases ${blases.size}, first builds $firstBuilds, rebuilds $rebuilds, compaction saved ${compactedBytesSaved shr 20} MiB"

    fun bindings(anchor: StationaryWorldAnchor): TerrainAccel.Bindings? {
        val slot = committed ?: return null
        return TerrainAccel.Bindings(context, slot.tlas.handle(), slot.geometryTable.handle(), 0L,
            slot.geometryTable.size(), anchor.version, slot, proxyRequests.acquire(slot.count, slot.sceneRevision))
    }

    fun invalidate(sections: TerrainSections) {
        dropCommitted(sections)
        proxyRequests.invalidate()
    }

    fun reportPressure(failure: Throwable) {
        if (!pressured) logger.warn("GPU memory exhausted; sections stay proxies until memory frees: {}", failure.message)
        pressured = true
    }

    private fun relievePressure() {
        if (pressured) logger.info("GPU memory pressure cleared; sections build again")
        pressured = false
    }

    private fun buildBlases(commandBuffer: VkCommandBuffer, sections: TerrainSections, ready: List<TerrainSections.Section>): Boolean {
        if (ready.isEmpty()) return false
        val builds = ArrayList<BlasBuild>(ready.size)
        var exhausted = false
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_UPLOAD).use {
            for (section in ready) {
                val packet = requireNotNull(section.ready)
                if (packet.empty) {
                    sections.land(section, null)
                    continue
                }
                try {
                    builds += prepare(commandBuffer, section, packet)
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
        GpuBarriers.afterTransfer(commandBuffer)
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS).use { recordBuilds(commandBuffer, builds) }
        GpuBarriers.afterAccelerationStructureBuild(commandBuffer)
        recordedCompaction = recordCompactedSizes(commandBuffer, builds)
        for (build in builds) {
            if (build.section.blas == null) firstBuilds++ else rebuilds++
            sections.land(build.section, build.blas)
        }
        return true
    }

    private fun prepare(commandBuffer: VkCommandBuffer, section: TerrainSections.Section, packet: SectionBuildPacket): BlasBuild {
        val prepared = packet.prepared
        val attrs = packet.accel.attrs
        val owned = ArrayList<AutoCloseable>()
        try {
            val micromap = if (!BlasSizer.micromapsEnabled || packet.opacity.indices.isEmpty()) null
                else OpacityMicromap.create(device, packet.opacity).also(owned::add)
            val sizing = if (micromap == null) packet.sizing
                else BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount, packet.opacity, micromap.handle)
            val records = recordsPool.allocate(maxOf(attrs.size * Int.SIZE_BYTES.toLong(), TriangleRecord.BYTES.toLong()),
                TriangleRecord.DEVICE_ALIGNMENT).also(owned::add)
            val storage = uncompactedPool.allocate(sizing.storageBytes, AS_STORAGE_ALIGNMENT).also(owned::add)
            val acceleration = AccelerationStructure.create(device, storage.buffer,
                AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).also(owned::add)
            val scratch = transient.allocate(sizing.scratchBytes, scratchAlignment).address
            val positions = transient.allocate(prepared.vertices.size * Float.SIZE_BYTES.toLong(), Float.SIZE_BYTES.toLong())
            val recordUpload = stageUpload(attrs.size * Int.SIZE_BYTES.toLong()) { it.asIntBuffer().put(attrs) }
            val positionUpload = stageUpload(positions.size) { it.asFloatBuffer().put(prepared.vertices) }
            val opacityIndices = micromap?.record(commandBuffer, packet.opacity, scratch) { size, fill ->
                val destination = transient.allocate(size, OpacityMicromapData.ALIGNMENT)
                copyUpload(commandBuffer, stageUpload(size, fill), destination.buffer.handle(), destination.offset)
                destination.address
            } ?: 0L
            copyUpload(commandBuffer, recordUpload, records.handle, 0L)
            copyUpload(commandBuffer, positionUpload, positions.buffer.handle(), positions.offset)
            val firstQuadCount = if (prepared.opaqueTriCount > 0) packet.accel.opaqueQuadCount else packet.accel.nonOpaqueQuadCount
            val blas = TerrainBlas(section, acceleration, storage, records, micromap, prepared.geometryCounts,
                firstQuadCount, packet.accel.nonOpaqueQuadCount,
                packet.accel.mayContainGlass(), packet.debugBounds, ::onBlasClosed)
            blases += blas
            ownerByRecordSlice[records] = blas
            return BlasBuild(section, blas, packet, positions.address, scratch, opacityIndices)
        } catch (failure: Throwable) {
            owned.asReversed().forEach(AutoCloseable::close)
            throw failure
        }
    }

    private fun recordBuilds(commandBuffer: VkCommandBuffer, builds: List<BlasBuild>) {
        val stackBytes = builds.size * BUILD_STACK_BYTES
        if (buildStack.size < stackBytes) buildStack = MemoryStack.create(stackBytes)
        buildStack.push().use { stack ->
            val infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(builds.size, stack)
            val ranges = stack.mallocPointer(builds.size)
            for ((index, build) in builds.withIndex()) {
                val prepared = build.packet.prepared
                val counts = prepared.geometryCounts
                val geometries = VkAccelerationStructureGeometryKHR.calloc(counts.size, stack)
                val buildRanges = VkAccelerationStructureBuildRangeInfoKHR.calloc(counts.size, stack)
                var vertexBase = 0
                for (geometry in counts.indices) {
                    val vertices = counts[geometry] * TerrainLayout.VERTICES_PER_TRIANGLE
                    fillTriangleGeom(stack, geometries[geometry], build.positions + vertexBase * TerrainLayout.VERTEX_BYTES,
                        vertices - 1, opaque = geometry == 0 && prepared.opaqueTriCount > 0)
                    if (build.blas.micromapHandle != 0L) {
                        attachOpacityMicromap(stack, geometries[geometry].geometry().triangles(), build.packet.opacity, geometry,
                            build.blas.micromapHandle, build.opacityIndices + vertexBase / TerrainLayout.VERTICES_PER_TRIANGLE * Int.SIZE_BYTES.toLong())
                    }
                    buildRanges[geometry].primitiveCount(counts[geometry])
                    vertexBase += vertices
                }
                infos[index].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                    .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                    .flags(TERRAIN_BLAS_BUILD_FLAGS)
                    .mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                    .geometryCount(counts.size)
                    .pGeometries(geometries)
                    .dstAccelerationStructure(build.blas.handle)
                    .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(build.scratch))
                ranges.put(index, buildRanges.address())
            }
            AS.vkCmdBuildAccelerationStructuresKHR(commandBuffer, infos, ranges)
        }
    }

    private fun recordCompactedSizes(commandBuffer: VkCommandBuffer, builds: List<BlasBuild>): CompactionBatch {
        val pool = MemoryStack.stackPush().use { stack ->
            val info = VkQueryPoolCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                .queryType(AS.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR).queryCount(builds.size)
            val output = stack.mallocLong(1)
            VulkanMemory.checkVk(VK10.vkCreateQueryPool(device, info, null, output), "vkCreateQueryPool")
            output[0]
        }
        VK10.vkCmdResetQueryPool(commandBuffer, pool, 0, builds.size)
        MemoryStack.stackPush().use { stack ->
            val handles = stack.mallocLong(builds.size)
            for ((index, build) in builds.withIndex()) handles.put(index, build.blas.handle)
            AS.vkCmdWriteAccelerationStructuresPropertiesKHR(commandBuffer, handles,
                AS.VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR, pool, 0)
        }
        return CompactionBatch(pool, builds.map { it.section to it.blas })
    }

    private fun takeCompletedCompactions(): List<CompactionBatch> {
        val done = ArrayList<CompactionBatch>()
        while (compactions.firstOrNull()?.let { context.isComplete(it.token) } == true) done += compactions.removeFirst()
        return done
    }

    /** Copies each still-current BLAS of the finished [batches] into storage of its compacted size. */
    private fun compact(commandBuffer: VkCommandBuffer, sections: TerrainSections, batches: List<CompactionBatch>) {
        if (batches.isEmpty()) return
        var copied = false
        var exhausted = false
        for (batch in batches) {
            val sizes = LongArray(batch.builds.size)
            VulkanMemory.checkVk(VK10.vkGetQueryPoolResults(device, batch.queryPool, 0, sizes.size, sizes, Long.SIZE_BYTES.toLong(),
                VK10.VK_QUERY_RESULT_64_BIT), "vkGetQueryPoolResults")
            VK10.vkDestroyQueryPool(device, batch.queryPool, null)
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

    private fun onBlasClosed(blas: TerrainBlas, ownedGeometry: Boolean) {
        blases.remove(blas)
        ownerByBlasSlice.remove(blas.storage, blas)
        if (ownedGeometry) ownerByRecordSlice.remove(blas.records, blas)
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
        val compacted = source.moveInto(acceleration, storage)
        ownerByRecordSlice[compacted.records] = compacted
        ownerByBlasSlice[storage] = compacted
        return compacted
    }

    private fun defragment(commandBuffer: VkCommandBuffer, sections: TerrainSections) {
        val recordsMoved = recordsPool.recordDefragPass { slice, oldBuffer, newBuffer ->
            val blas = ownerByRecordSlice[slice] ?: return@recordDefragPass null
            if (sections.section(blas.section.key) !== blas.section || blas.section.blas !== blas) return@recordDefragPass null
            MemoryStack.stackPush().use { stack ->
                val copy = VkBufferCopy.calloc(1, stack)
                copy[0].srcOffset(0L).dstOffset(0L).size(slice.size)
                VK10.vkCmdCopyBuffer(commandBuffer, oldBuffer, newBuffer, copy)
            }
            sections.markSlotDirty(blas.section)
            GpuBufferPool.DefragOutcome()
        }
        if (recordsMoved > 0) GpuBarriers.afterTransfer(commandBuffer)

        val blasMoved = blasPool.recordDefragPass { slice, _, newBuffer ->
            val blas = ownerByBlasSlice[slice] ?: return@recordDefragPass null
            if (sections.section(blas.section.key) !== blas.section || blas.section.blas !== blas) return@recordDefragPass null
            val replacement = AccelerationStructure.createOnHandle(
                device, newBuffer, slice.size, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
            )
            MemoryStack.stackPush().use { stack ->
                AS.vkCmdCopyAccelerationStructureKHR(commandBuffer, VkCopyAccelerationStructureInfoKHR.calloc(stack)
                    .sType(AS.VK_STRUCTURE_TYPE_COPY_ACCELERATION_STRUCTURE_INFO_KHR)
                    .src(blas.handle).dst(replacement.handle())
                    .mode(AS.VK_COPY_ACCELERATION_STRUCTURE_MODE_CLONE_KHR))
            }
            val previous = blas.swapAcceleration(replacement)
            sections.markSlotDirty(blas.section)
            GpuBufferPool.DefragOutcome(previous::close)
        }
        if (blasMoved > 0) GpuBarriers.afterAccelerationStructureBuild(commandBuffer)
    }

    private fun writeTlas(commandBuffer: VkCommandBuffer, sections: TerrainSections, anchor: StationaryWorldAnchor,
        proxyAddress: Long, slot: TerrainAccel.TlasSlot) {
        val count = sections.instanceCount
        val origin = SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ)
        slot.dirty.or(sections.changed)
        if (slot.origin != origin) slot.dirty.set(0, count)
        val originX = SectionPos.sectionToBlockCoord(anchor.sectionX)
        val originY = SectionPos.sectionToBlockCoord(anchor.sectionY)
        val originZ = SectionPos.sectionToBlockCoord(anchor.sectionZ)
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
            writeRuns(commandBuffer, slot.dirty, count, TerrainLayout.INSTANCE_BYTES, slot.instances) { address, index ->
                writeInstance(address, sections.slot(index), originX, originY, originZ, proxyAddress)
            }
            writeRuns(commandBuffer, slot.dirty, count, TerrainLayout.SLOT_GEOMETRY_BYTES, slot.geometryTable) { address, index ->
                writeGeometryRecords(address, sections.slot(index)?.blas)
            }
            GpuBarriers.afterTransfer(commandBuffer)
        }
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_TLAS).use {
            MemoryStack.stackPush().use { stack ->
                val geometry = tlasGeometry(stack)
                geometry[0].geometry().instances().data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(slot.instancesAddress))
                val info = tlasBuildInfo(stack, geometry)
                    .dstAccelerationStructure(slot.tlas.handle())
                    .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(slot.scratchAddress))
                val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                range[0].primitiveCount(count)
                AS.vkCmdBuildAccelerationStructuresKHR(commandBuffer, info, stack.pointers(range.address()))
            }
            GpuBarriers.afterAccelerationStructureBuild(commandBuffer)
        }
        slot.count = count
    }

    private fun commit(sections: TerrainSections, slot: TerrainAccel.TlasSlot, origin: Long, token: GpuCompletionToken) {
        for (other in ring) if (other !== slot) other.dirty.or(sections.changed)
        sections.changed.clear()
        slot.dirty.clear()
        slot.origin = origin
        slot.sceneRevision = sections.sceneRevision
        committed = slot
        retire(sections, token)
        HardwarePathTracer.sectionsChanged(sections.takeLandedEdits())
    }

    private fun dropCommitted(sections: TerrainSections) {
        committed = null
        for (slot in ring) slot.origin = Long.MIN_VALUE
        retire(sections, context.lastSubmittedToken())
        sections.changed.clear()
        HardwarePathTracer.sectionsChanged(sections.takeLandedEdits())
    }

    private fun retire(sections: TerrainSections, token: GpuCompletionToken) {
        for (blas in sections.retired) context.retire(token) { blas.close() }
        sections.retired.clear()
    }

    private fun acquireSlot(capacity: Int): TerrainAccel.TlasSlot {
        val completed = context.completedToken()
        val index = ring.indexOfFirst { it !== committed && it.lastUse.let { use -> use == null || use <= completed } }
        if (index >= 0 && ring[index].capacity >= capacity) return ring[index]
        val slot = createSlot(capacity)
        if (index >= 0) ring.set(index, slot).close() else ring += slot
        return slot
    }

    private fun createSlot(capacity: Int): TerrainAccel.TlasSlot {
        val sizing = MemoryStack.stackPush().use { stack ->
            val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
            AS.vkGetAccelerationStructureBuildSizesKHR(device, AS.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                tlasBuildInfo(stack, tlasGeometry(stack))[0], stack.ints(capacity), sizes)
            BlasSizing(sizes.buildScratchSize(), sizes.accelerationStructureSize())
        }
        val owned = ArrayList<AutoCloseable>()
        try {
            val storage = DeviceBuffer.createDeviceLocal(device, sizing.storageBytes,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true).also(owned::add)
            val tlas = AccelerationStructure.create(device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .also(owned::add)
            val instances = DeviceBuffer.createDeviceLocal(device, capacity * TerrainLayout.INSTANCE_BYTES,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true).also(owned::add)
            val table = DeviceBuffer.createDeviceLocal(device, capacity * TerrainLayout.SLOT_GEOMETRY_BYTES,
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

    private fun tlasBuildInfo(stack: MemoryStack, geometry: VkAccelerationStructureGeometryKHR.Buffer) =
        VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack).also {
            it[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .flags(AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                .mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .geometryCount(1).pGeometries(geometry)
        }

    /** Stages the dirty slots of [dirty] back to back and copies them into [target] with one region per run. */
    private inline fun writeRuns(commandBuffer: VkCommandBuffer, dirty: BitSet, limit: Int, stride: Long,
        target: DeviceBuffer, write: (Long, Int) -> Unit) {
        var runs = 0
        var slots = 0
        forEachRun(dirty, limit) { start, end ->
            runs++
            slots += end - start
        }
        if (runs == 0) return
        val source = staging.allocate(slots * stride, Int.SIZE_BYTES.toLong())
        VkBufferCopy.calloc(runs).use { copies ->
            var packed = 0L
            var run = 0
            forEachRun(dirty, limit) { start, end ->
                copies[run++].srcOffset(source.offset + packed).dstOffset(start * stride).size((end - start) * stride)
                for (index in start until end) {
                    write(source.address + packed, index)
                    packed += stride
                }
            }
            VK10.vkCmdCopyBuffer(commandBuffer, source.buffer.handle(), target.handle(), copies)
        }
    }

    private inline fun forEachRun(dirty: BitSet, limit: Int, action: (Int, Int) -> Unit) {
        var start = dirty.nextSetBit(0)
        while (start in 0 until limit) {
            val end = minOf(dirty.nextClearBit(start), limit)
            action(start, end)
            start = dirty.nextSetBit(end)
        }
    }

    private fun writeInstance(address: Long, section: TerrainSections.Section?, originX: Int, originY: Int, originZ: Int,
        proxyAddress: Long) {
        MemoryUtil.memSet(address, 0, TerrainLayout.INSTANCE_BYTES)
        if (section == null) return
        val blas = section.blas
        if (blas == null && section.state == SectionState.EMPTY) return
        val instance = VkAccelerationStructureInstanceKHR.create(address)
        val translation = intArrayOf(
            SectionPos.sectionToBlockCoord(SectionPos.x(section.key)) - originX,
            SectionPos.sectionToBlockCoord(SectionPos.y(section.key)) - originY,
            SectionPos.sectionToBlockCoord(SectionPos.z(section.key)) - originZ,
        )
        val transform = instance.transform()
        for (row in 0 until AXES) {
            transform.matrix(row * TRANSFORM_COLUMNS + row, 1f)
            transform.matrix(row * TRANSFORM_COLUMNS + AXES, translation[row].toFloat())
        }
        val mask = when {
            blas == null -> TerrainLayout.PROXY_MASK
            blas.glass -> TerrainLayout.TERRAIN_MASK or TerrainLayout.GLASS_MASK
            else -> TerrainLayout.TERRAIN_MASK
        }
        instance.instanceCustomIndex(section.slot * TerrainLayout.GEOMETRIES_PER_SLOT).mask(mask)
            .accelerationStructureReference(blas?.address ?: proxyAddress)
    }

    private fun writeGeometryRecords(address: Long, blas: TerrainBlas?) {
        MemoryUtil.memSet(address, 0, TerrainLayout.SLOT_GEOMETRY_BYTES)
        if (blas == null) return
        var recordsAddress = blas.recordsAddress
        for ((geometry, count) in blas.geometryCounts.withIndex()) {
            val record = address + geometry * TerrainLayout.GEOMETRY_RECORD_BYTES
            val quadCount = if (geometry == 0) blas.firstGeometryQuadCount else blas.secondGeometryQuadCount
            MemoryUtil.memPutLong(record + TerrainLayout.GEOMETRY_TRIANGLES_OFFSET, recordsAddress)
            MemoryUtil.memPutInt(record + TerrainLayout.GEOMETRY_QUAD_COUNT_OFFSET, quadCount)
            recordsAddress += (count - quadCount) * TriangleRecord.BYTES.toLong()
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
        compactions.forEach { VK10.vkDestroyQueryPool(device, it.queryPool, null) }
        compactions.clear()
        recordedCompaction?.let { VK10.vkDestroyQueryPool(device, it.queryPool, null) }
        recordedCompaction = null
        proxyRequests.close()
        proxyBlas?.close()
        proxyBlas = null
        committed = null
        ring.forEach(TerrainAccel.TlasSlot::close)
        ring.clear()
        blases.toList().forEach(TerrainBlas::close)
        val completed = context.completedToken()
        transient.reclaim(completed)
        staging.reclaim(completed)
        recordsPool.finishCompletedDefragPass(completed)
        blasPool.finishCompletedDefragPass(completed)
        transient.close()
        staging.close()
        recordsPool.close()
        blasPool.close()
        uncompactedPool.close()
        BlasSizer.clear()
    }

    private companion object {
        const val AS_STORAGE_ALIGNMENT = 256L
        const val STRUCT_ALIGNMENT = Long.SIZE_BYTES
        const val AXES = 3
        const val TRANSFORM_COLUMNS = AXES + 1

        /** Upper bound of [MemoryStack] bytes one BLAS build's structs take, each padded to the 8-byte struct alignment. */
        val BUILD_STACK_BYTES = listOf(VkAccelerationStructureBuildGeometryInfoKHR.SIZEOF, VkDeviceOrHostAddressKHR.SIZEOF,
            Long.SIZE_BYTES).sumOf { it + STRUCT_ALIGNMENT } + TerrainLayout.GEOMETRIES_PER_SLOT * listOf(
            VkAccelerationStructureGeometryKHR.SIZEOF, VkAccelerationStructureBuildRangeInfoKHR.SIZEOF,
            VkAccelerationStructureGeometryTrianglesDataKHR.SIZEOF, VkDeviceOrHostAddressConstKHR.SIZEOF,
            VkAccelerationStructureTrianglesOpacityMicromapEXT.SIZEOF, VkMicromapUsageEXT.SIZEOF,
        ).sumOf { it + STRUCT_ALIGNMENT }
    }
}

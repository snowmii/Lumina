package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.scene.AS_STORAGE_ALIGNMENT
import me.snowmii.lumina.scene.AccelResources
import me.snowmii.lumina.scene.BlasGeometry
import me.snowmii.lumina.scene.BlasKind
import me.snowmii.lumina.scene.queryBlasSizing
import me.snowmii.lumina.scene.BlasSizing
import me.snowmii.lumina.scene.PooledBlas
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.closingOnFailure
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.triangleBlasSizingStackBytes
import me.snowmii.lumina.vk.commands.AsyncComputeQueue
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.util.BitSet

internal class PackedFeature(val geometries: List<BlasGeometry>, val vertexBytes: Long, val recordBytes: Long)

internal class FeatureSync(val token: CompletionToken?, val exhausted: Boolean)

internal class DynamicBlasSlot : AutoCloseable {
    private var storage: DeviceBuffer? = null
    private var blas: AccelerationStructure? = null
    var records: DeviceBuffer? = null
        private set
    var recordsAddress = 0L
        private set
    var geometries: List<BlasGeometry> = emptyList()
    var triangleCount = 0
    private var lastUse: CompletionToken? = null

    fun markUsed(token: CompletionToken) {
        if (lastUse?.let { it < token } != false) lastUse = token
    }

    fun isBusy(completed: CompletionToken): Boolean = lastUse?.let { it > completed } == true
    val handle: Long get() = blas?.handle() ?: VK10.VK_NULL_HANDLE
    val address: Long get() = blas?.deviceAddress() ?: 0L

    fun ensure(resources: AccelResources, storageBytes: Long, recordBytes: Long) {
        val device = resources.device
        if (storage == null || storage!!.size() < storageBytes) {
            blas?.close(); blas = null
            storage?.close(); storage = null
            val cap = VulkanMemory.nextPowerOfTwo(maxOf(storageBytes, AS_STORAGE_ALIGNMENT))
            val buf = DeviceBuffer.createDeviceLocal(
                device, cap, resources.blasUsage, true, resources.sharedQueueFamilies,
            )
            storage = buf
            blas = AccelerationStructure.create(device, buf, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, cap)
        }
        if (records == null || records!!.size() < recordBytes) {
            records?.close(); records = null
            val cap = VulkanMemory.nextPowerOfTwo(maxOf(recordBytes, TriangleRecord.DEVICE_ALIGNMENT))
            val buf = DeviceBuffer.createDeviceLocal(
                device, cap, resources.recordUsage, true, resources.sharedQueueFamilies,
            )
            records = buf
            recordsAddress = buf.deviceAddress(device)
        }
    }

    override fun close() {
        blas?.close(); blas = null
        storage?.close(); storage = null
        records?.close(); records = null
        recordsAddress = 0L
        geometries = emptyList()
        triangleCount = 0
    }
}

internal class DynamicBlasRing(private val resources: AccelResources) : AutoCloseable {
    private val slots = ArrayList<DynamicBlasSlot>()

    fun acquire(committed: DynamicBlasSlot?): DynamicBlasSlot {
        val completed = resources.context.completedToken()
        for (candidate in slots) {
            if (candidate !== committed && !candidate.isBusy(completed)) return candidate
        }
        return DynamicBlasSlot().also { slots += it }
    }

    override fun close() {
        slots.forEach(DynamicBlasSlot::close)
        slots.clear()
    }
}

internal class FeatureBlases(private val resources: AccelResources) : AutoCloseable {
    private val sections = ArrayList<StaticFeatureSection>()
    private val blases = ArrayList<PooledBlas>()
    private val retired = ArrayList<PooledBlas>()
    private val sizingCache = Long2ObjectOpenHashMap<BlasSizing>()
    private val dynamicRing = DynamicBlasRing(resources)
    private val viewerRing = DynamicBlasRing(resources)
    private val asyncQueue: AsyncComputeQueue = resources.context.asyncCompute()
    private var commandBuffer: VkCommandBuffer? = null
    private val builds = ArrayList<TriangleBlasBuild>()
    private var exhausted = false
    private val poser = FeaturePoser(resources)

    val computeSemaphore: Long get() = asyncQueue.semaphore

    var dynamicSlot: DynamicBlasSlot? = null
        private set
    var viewerSlot: DynamicBlasSlot? = null
        private set
    val changed = BitSet()
    var layoutChanged = false; private set
    val count: Int get() = FIRST_STATIC_SLOT + sections.size
    fun blasAt(slot: Int): PooledBlas = blases[slot - FIRST_STATIC_SLOT]
    fun sectionKeyAt(slot: Int): Long = sections[slot - FIRST_STATIC_SLOT].key
    fun lightBaseAt(slot: Int): Int = sections[slot - FIRST_STATIC_SLOT].lightBase
    val worldTriangleCount: Int get() = blases.sumOf(PooledBlas::triangleCount) + (dynamicSlot?.triangleCount ?: 0)
    val viewerTriangleCount: Int get() = viewerSlot?.triangleCount ?: 0

    fun sync(
        scene: FeatureScene,
        capture: FeatureCapture?,
        origin: Long,
        terrainSections: TerrainSections,
    ): FeatureSync {
        builds.clear()
        exhausted = false
        val token = asyncQueue.submitIfNonEmpty { cb ->
            this.commandBuffer = cb
            try {
                FrameInstrumentation.cpu(FrameInstrumentation.Zone.ACCEL_FEATURES).use {
                    if (capture != null) scene.collectFrame(capture, origin, terrainSections, this)
                    for (section in scene.removed) if (!section.placed) remove(section)
                    scene.removed.clear()
                    poser.record(cb, resources.asyncArenas)
                }
                if (builds.isEmpty()) return@submitIfNonEmpty false
                FrameInstrumentation.cpu(FrameInstrumentation.Zone.ACCEL_RECORD).use {
                    cb.barrierAfterTransfer()
                    cb.buildTriangleBlases(builds, TerrainLayout.VERTEX_BYTES, resources::buildStackOfAtLeast)
                    cb.barrierAfterAccelerationStructureBuild()
                }
                true
            } finally {
                poser.reset()
                builds.clear()
                this.commandBuffer = null
            }
        }
        if (token != null) {
            resources.asyncArenas.seal(token)
            poser.retirePending { action -> asyncQueue.retire(token, action) }
        }
        return FeatureSync(token, exhausted)
    }

    fun waitIdle() {
        asyncQueue.waitIdle()
    }

    fun place(section: StaticFeatureSection, stream: DirectFeatureStream): Boolean {
        val packed = packGeometries(stream) ?: return false
        val blas = try {
            val sizing = querySizingCached(packed.geometries, BlasKind.STATIC_FEATURE)
            closingOnFailure { owned ->
                val records = resources.records.allocate(packed.recordBytes, TriangleRecord.DEVICE_ALIGNMENT).also(owned::add)
                val created = resources.createBlas(resources.blasStorage, sizing.storageBytes, owned)
                PooledBlas(created.acceleration, created.storage, records, packed.geometries, resources.blases::remove)
            }.also { stage(it.handle, it.records.handle, it.recordsAddress, packed, sizing, BlasKind.STATIC_FEATURE, stream) }
        } catch (oom: GpuMemoryExhaustedException) {
            resources.reportPressure(oom); exhausted = true
            return false
        }
        resources.blases += blas
        resources.frame.featureBlases++
        if (holds(section)) {
            retired += blases.set(section.slot - FIRST_STATIC_SLOT, blas)
        } else {
            section.slot = FIRST_STATIC_SLOT + sections.size
            sections += section
            blases += blas
            layoutChanged = true
        }
        changed.set(section.slot)
        return true
    }

    fun placeDynamic(stream: DirectFeatureStream): Boolean = placeTail(stream, dynamicRing, dynamicSlot, DYNAMIC_SLOT) {
        dynamicSlot = it
    }

    fun placeViewer(stream: DirectFeatureStream): Boolean = placeTail(stream, viewerRing, viewerSlot, VIEWER_SLOT) {
        viewerSlot = it
    }

    private fun placeTail(
        stream: DirectFeatureStream,
        ring: DynamicBlasRing,
        current: DynamicBlasSlot?,
        slotIndex: Int,
        assign: (DynamicBlasSlot?) -> Unit,
    ): Boolean {
        val packed = packGeometries(stream)
        if (packed == null) {
            if (current != null) {
                assign(null)
                changed.set(slotIndex)
            }
            return true
        }
        val slot = ring.acquire(current)
        try {
            val sizing = querySizingCached(packed.geometries, BlasKind.DYNAMIC_FEATURE)
            slot.ensure(resources, sizing.storageBytes, packed.recordBytes)
            slot.geometries = packed.geometries
            slot.triangleCount = packed.geometries.sumOf(BlasGeometry::triangleCount)
            stage(
                slot.handle, requireNotNull(slot.records).handle(), slot.recordsAddress,
                packed, sizing, BlasKind.DYNAMIC_FEATURE, stream,
            )
        } catch (oom: GpuMemoryExhaustedException) {
            resources.reportPressure(oom); exhausted = true
            return false
        }
        resources.frame.featureBlases++
        assign(slot)
        changed.set(slotIndex)
        return true
    }

    fun clearDynamic() {
        if (dynamicSlot == null) return
        dynamicSlot = null
        changed.set(DYNAMIC_SLOT)
    }

    fun clearViewer() {
        if (viewerSlot == null) return
        viewerSlot = null
        changed.set(VIEWER_SLOT)
    }

    private fun remove(section: StaticFeatureSection) {
        if (!holds(section)) { section.slot = -1; return }
        val slot = section.slot
        val idx = slot - FIRST_STATIC_SLOT
        retired += blases[idx]
        val lastSection = sections.removeAt(sections.lastIndex)
        val lastBlas = blases.removeAt(blases.lastIndex)
        if (lastSection !== section) {
            sections[idx] = lastSection
            blases[idx] = lastBlas
            lastSection.slot = slot
            changed.set(slot)
        }
        section.slot = -1
        layoutChanged = true
    }

    private fun holds(section: StaticFeatureSection): Boolean {
        val idx = section.slot - FIRST_STATIC_SLOT
        return idx in sections.indices && sections[idx] === section
    }

    fun clearChangeFlags() { changed.clear(); layoutChanged = false }

    fun markSubmitted(token: CompletionToken) {
        dynamicSlot?.markUsed(token)
        viewerSlot?.markUsed(token)
        for (old in retired) resources.context.retire(token, old::close)
        retired.clear()
    }

    fun clearAll() {
        for (section in sections) section.slot = -1
        retired += blases
        sections.clear(); blases.clear()
        dynamicSlot = null; viewerSlot = null; changed.clear(); layoutChanged = true
    }

    override fun close() {
        asyncQueue.waitIdle()
        for (section in sections) section.slot = -1
        blases.forEach(PooledBlas::close)
        retired.forEach(PooledBlas::close)
        sections.clear(); blases.clear(); retired.clear(); sizingCache.clear(); changed.clear()
        dynamicSlot = null
        viewerSlot = null
        dynamicRing.close()
        viewerRing.close()
        poser.close()
    }

    private fun stage(
        blasHandle: Long, recordsHandle: Long, recordsAddress: Long,
        packed: PackedFeature, sizing: BlasSizing, kind: BlasKind, stream: DirectFeatureStream,
    ) {
        val cb = requireNotNull(commandBuffer)
        val arenas = resources.asyncArenas
        val scratch = arenas.transient.allocate(sizing.scratchBytes, resources.scratchAlignment).address
        val positions = arenas.transient.allocate(packed.vertexBytes, Float.SIZE_BYTES.toLong())
        var vertexBase = 0L
        var recordBase = 0L
        fun stageBucket(bucket: DirectMaterialBucket) {
            if (bucket.isEmpty) return
            val capturedQuadVertexBytes = bucket.quadCount.toLong() * DirectMaterialBucket.FLOATS_PER_QUAD * Float.SIZE_BYTES
            val capturedQuadRecordBytes = bucket.quadCount.toLong() * TriangleRecord.BYTES
            val gpuVertexBytes = (bucket.posedTriangles + bucket.particleTriangles).toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            val gpuRecordBytes = (bucket.posedFaces + bucket.particleCount).toLong() * TriangleRecord.BYTES
            val tailVertexBytes = bucket.tailCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            val tailRecordBytes = bucket.tailCount.toLong() * TriangleRecord.BYTES
            if (capturedQuadVertexBytes > 0L) {
                arenas.upload(cb, positions.buffer.handle(), positions.offset + vertexBase, capturedQuadVertexBytes) {
                    it.asFloatBuffer().put(bucket.quadVertices, 0, bucket.quadCount * DirectMaterialBucket.FLOATS_PER_QUAD)
                }
                arenas.upload(cb, recordsHandle, recordBase, capturedQuadRecordBytes) {
                    it.asIntBuffer().put(bucket.quadRecords, 0, bucket.quadCount * TriangleRecord.UINTS)
                }
            }
            poser.add(
                bucket,
                positions.address + vertexBase + capturedQuadVertexBytes,
                recordsAddress + recordBase + capturedQuadRecordBytes,
                cb, arenas,
            )
            if (tailVertexBytes > 0L) {
                arenas.upload(cb, positions.buffer.handle(), positions.offset + vertexBase + capturedQuadVertexBytes + gpuVertexBytes, tailVertexBytes) {
                    it.asFloatBuffer().put(bucket.tailVertices, 0, bucket.tailCount * DirectMaterialBucket.FLOATS_PER_TRIANGLE)
                }
                arenas.upload(cb, recordsHandle, recordBase + capturedQuadRecordBytes + gpuRecordBytes, tailRecordBytes) {
                    it.asIntBuffer().put(bucket.tailRecords, 0, bucket.tailCount * TriangleRecord.UINTS)
                }
            }
            vertexBase += bucket.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            recordBase += bucket.recordCount.toLong() * TriangleRecord.BYTES
        }
        stageBucket(stream.opaque)
        stageBucket(stream.nonOpaque)
        builds += TriangleBlasBuild(blasHandle, packed.geometries, positions.address, scratch, kind.flags)
    }

    private fun querySizingCached(geometries: List<BlasGeometry>, kind: BlasKind): BlasSizing {
        if (kind != BlasKind.STATIC_FEATURE) {
            return queryBlasSizing(
                resources.device, geometries, kind,
                stack = resources.buildStackOfAtLeast(triangleBlasSizingStackBytes(geometries.size)),
            )
        }
        var opaque = 0; var nonOpaque = 0
        for (g in geometries) if (g.opaque) opaque = g.triangleCount else nonOpaque = g.triangleCount
        val key = (opaque.toLong() shl 32) or (nonOpaque.toLong() and 0xFFFFFFFFL)
        sizingCache[key]?.let { return it }
        return queryBlasSizing(
            resources.device, geometries, kind,
            stack = resources.buildStackOfAtLeast(triangleBlasSizingStackBytes(geometries.size)),
        ).also { sizingCache.put(key, it) }
    }

    internal companion object {
        const val DYNAMIC_SLOT = 0
        const val VIEWER_SLOT = 1
        const val FIRST_STATIC_SLOT = 2

        fun packGeometries(stream: DirectFeatureStream): PackedFeature? {
            val geometries = ArrayList<BlasGeometry>(2)
            fun addBucket(bucket: DirectMaterialBucket, opaque: Boolean) {
                if (bucket.isEmpty) return
                geometries += BlasGeometry(bucket.triangleCount, opaque, bucket.totalQuadCount, indexed = true)
            }
            addBucket(stream.opaque, true)
            addBucket(stream.nonOpaque, false)
            if (geometries.isEmpty()) return null
            return PackedFeature(
                geometries, geometries.sumOf(BlasGeometry::triangleCount).toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                geometries.sumOf(BlasGeometry::recordBytes),
            )
        }
    }
}

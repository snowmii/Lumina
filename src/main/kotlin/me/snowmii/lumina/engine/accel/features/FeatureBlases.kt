package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.AS_STORAGE_ALIGNMENT
import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.BlasBatch
import me.snowmii.lumina.engine.accel.BlasKind
import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.BlasSizing
import me.snowmii.lumina.engine.accel.PooledBlas
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.UploadArenas
import me.snowmii.lumina.engine.accel.closingOnFailure
import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.triangleBlasSizingStackBytes
import me.snowmii.lumina.vk.commands.AsyncComputeQueue
import me.snowmii.lumina.vk.commands.GpuUse
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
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
    val use = GpuUse()
    val handle: Long get() = blas?.handle() ?: VK10.VK_NULL_HANDLE
    val address: Long get() = blas?.deviceAddress() ?: 0L

    fun ensure(device: VkDevice, storageBytes: Long, recordBytes: Long, sharedQueueFamilies: IntArray? = null) {
        if (storage == null || storage!!.size() < storageBytes) {
            blas?.close(); blas = null
            storage?.close(); storage = null
            val cap = VulkanMemory.nextPowerOfTwo(maxOf(storageBytes, AS_STORAGE_ALIGNMENT))
            val buf = DeviceBuffer.createDeviceLocal(
                device, cap,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                true,
                sharedQueueFamilies,
            )
            storage = buf
            blas = AccelerationStructure.create(device, buf, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, cap)
        }
        if (records == null || records!!.size() < recordBytes) {
            records?.close(); records = null
            val cap = VulkanMemory.nextPowerOfTwo(maxOf(recordBytes, TriangleRecord.DEVICE_ALIGNMENT))
            val buf = DeviceBuffer.createDeviceLocal(
                device, cap,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                true,
                sharedQueueFamilies,
            )
            records = buf
            recordsAddress = buf.deviceAddress(device)
        }
    }

    fun markUsed(token: CompletionToken) = use.mark(token)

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
            if (candidate !== committed && !candidate.use.isBusy(completed)) return candidate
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
    private val asyncArenas: UploadArenas = resources.createArenas()
    private var commandBuffer: VkCommandBuffer? = null
    private var batch: BlasBatch? = null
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
        asyncArenas.reclaim(asyncQueue.pollCompleted())
        val localBatch = BlasBatch()
        exhausted = false
        val token = asyncQueue.submitIfNonEmpty { cb ->
            this.commandBuffer = cb
            this.batch = localBatch
            try {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_FEATURES).use {
                    if (capture != null) scene.collectFrame(capture, origin, terrainSections, this)
                    for (section in scene.removed) if (!section.placed) remove(section)
                    scene.removed.clear()
                    poser.record(cb, asyncArenas)
                }
                if (localBatch.isEmpty) return@submitIfNonEmpty false
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_RECORD).use {
                    localBatch.record(cb, resources.buildStack)
                }
                true
            } finally {
                poser.reset()
                this.commandBuffer = null
                this.batch = null
            }
        }
        if (token != null) {
            asyncArenas.seal(token)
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
            slot.ensure(resources.device, sizing.storageBytes, packed.recordBytes, resources.sharedQueueFamilies)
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
        poser.markSubmitted(token)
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
        val completed = asyncQueue.completedToken()
        asyncArenas.seal(completed)
        asyncArenas.reclaim(completed)
        asyncArenas.close()
    }

    private fun stage(
        blasHandle: Long, recordsHandle: Long, recordsAddress: Long,
        packed: PackedFeature, sizing: BlasSizing, kind: BlasKind, stream: DirectFeatureStream,
    ) {
        val cb = requireNotNull(commandBuffer)
        val transient = asyncArenas.transient
        val scratch = transient.allocate(sizing.scratchBytes, resources.scratchAlignment).address
        val positions = transient.allocate(packed.vertexBytes, Float.SIZE_BYTES.toLong())
        var vertexBase = 0L
        var recordBase = 0L
        for (bucket in arrayOf(stream.opaque, stream.nonOpaque)) {
            if (bucket.isEmpty) continue
            val capturedVertexBytes = bucket.capturedTriangles.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            val capturedRecordBytes = (bucket.quadCount + bucket.tailCount).toLong() * TriangleRecord.BYTES
            if (capturedVertexBytes > 0L) {
                asyncArenas.upload(cb, positions.buffer.handle(), positions.offset + vertexBase, capturedVertexBytes) {
                    val f = it.asFloatBuffer()
                    f.put(bucket.quadVertices, 0, bucket.quadCount * DirectMaterialBucket.FLOATS_PER_QUAD)
                    f.put(bucket.tailVertices, 0, bucket.tailCount * DirectMaterialBucket.FLOATS_PER_TRIANGLE)
                }
                asyncArenas.upload(cb, recordsHandle, recordBase, capturedRecordBytes) {
                    val i = it.asIntBuffer()
                    i.put(bucket.quadRecords, 0, bucket.quadCount * TriangleRecord.UINTS)
                    i.put(bucket.tailRecords, 0, bucket.tailCount * TriangleRecord.UINTS)
                }
            }
            poser.add(bucket, positions.address + vertexBase + capturedVertexBytes, recordsAddress + recordBase + capturedRecordBytes)
            vertexBase += bucket.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            recordBase += bucket.recordCount.toLong() * TriangleRecord.BYTES
        }
        requireNotNull(batch) += TriangleBlasBuild(blasHandle, packed.geometries, positions.address, scratch, kind.flags)
    }

    private fun querySizingCached(geometries: List<BlasGeometry>, kind: BlasKind): BlasSizing {
        var opaque = 0; var nonOpaque = 0
        for (g in geometries) if (g.opaque) opaque = g.triangleCount else nonOpaque = g.triangleCount
        val key = (opaque.toLong() shl 32) or (nonOpaque.toLong() shl 2) or kind.ordinal.toLong()
        sizingCache[key]?.let { return it }
        return BlasSizer.querySizing(
            geometries, kind,
            stack = resources.buildStack.ofAtLeast(triangleBlasSizingStackBytes(geometries.size)),
        ).also { sizingCache.put(key, it) }
    }

    internal companion object {
        const val DYNAMIC_SLOT = 0
        const val VIEWER_SLOT = 1
        const val FIRST_STATIC_SLOT = 2

        fun packGeometries(stream: DirectFeatureStream): PackedFeature? {
            val geometries = ArrayList<BlasGeometry>(2)
            for (bucket in arrayOf(stream.opaque, stream.nonOpaque)) if (!bucket.isEmpty) geometries += BlasGeometry(
                bucket.triangleCount, bucket === stream.opaque, bucket.quadCount,
                TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, TerrainLayout.INDEXED_TEXTURE_FLAG,
            )
            if (geometries.isEmpty()) return null
            return PackedFeature(
                geometries, geometries.sumOf(BlasGeometry::triangleCount).toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                geometries.sumOf(BlasGeometry::recordBytes),
            )
        }
    }
}

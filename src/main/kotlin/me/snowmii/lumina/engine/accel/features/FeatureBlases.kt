package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.engine.accel.AS_STORAGE_ALIGNMENT
import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.BlasBatch
import me.snowmii.lumina.engine.accel.BlasBuild
import me.snowmii.lumina.engine.accel.BlasKind
import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.BlasSizing
import me.snowmii.lumina.engine.accel.PooledBlas
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.closingOnFailure
import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.triangleBlasSizingStackBytes
import me.snowmii.lumina.vk.commands.GpuUse
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

internal enum class FeatureBucket {
    DYNAMIC,
    PARTICLES,
    VIEWER,
}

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
    var layout = FeatureLayout.EMPTY
    val geometries: List<BlasGeometry> get() = layout.geometries
    val triangleCount: Int get() = geometries.sumOf { it.triangleCount }
    val use = GpuUse()

    override fun close() {
        acceleration.close()
        storage.close()
        records.close()
    }
}

internal class StaticFeatureBlas(
    acceleration: AccelerationStructure,
    storage: GpuBufferPool.Slice,
    records: GpuBufferPool.Slice,
    geometries: List<BlasGeometry>,
    val version: Long,
    onClose: (PooledBlas) -> Unit,
) : PooledBlas(acceleration, storage, records, geometries, onClose)

/** A TLAS entry placed at section [key]; [slot] is set when the BLAS comes from the per-frame ring. */
internal class FeatureInstance(
    val key: Long,
    val mask: Int,
    val address: Long,
    val recordsAddress: Long,
    val geometries: List<BlasGeometry>,
    val slot: DynamicBlasSlot? = null,
    val lightBase: Int = 0,
) {
    constructor(slot: DynamicBlasSlot, key: Long, mask: Int) :
        this(key, mask, slot.address, slot.recordsAddress, slot.geometries, slot)
}

/**
 * Builds the BLASes of entities, block entities and particles: one static BLAS per captured section, plus a
 * ring of reusable BLASes for the dynamic, particle and viewer buckets. A bucket whose triangle layout is unchanged
 * is refit from its previous BLAS; any other change rebuilds it.
 */
internal class FeatureBlases(private val resources: AccelResources) : AutoCloseable {
    private class BucketState {
        var slot: DynamicBlasSlot? = null
        var revision = 0L
        var origin = Long.MIN_VALUE
    }

    private val geometry = FeatureGeometryGroups()
    private var poseExpander: GpuPoseExpander? = null
    private val ring = ArrayList<DynamicBlasSlot>()
    private val refitSources = ArrayList<DynamicBlasSlot>(FeatureBucket.entries.size)
    private val buckets = Array(FeatureBucket.entries.size) { BucketState() }
    private val staticBlases = Long2ObjectOpenHashMap<StaticFeatureBlas>()
    private val retiredStatic = ArrayList<StaticFeatureBlas>()
    private var syncedStaticRevision = -1L

    var staticTriangleCount = 0
        private set

    val dynamicTriangleCount: Int
        get() = (state(FeatureBucket.DYNAMIC).slot?.triangleCount ?: 0) +
            (state(FeatureBucket.PARTICLES).slot?.triangleCount ?: 0)

    val viewerTriangleCount: Int
        get() = state(FeatureBucket.VIEWER).slot?.triangleCount ?: 0

    fun hasChanges(scene: FeatureScene, origin: Long): Boolean =
        scene.staticRevision != syncedStaticRevision ||
            isBucketDirty(FeatureBucket.DYNAMIC, scene.dynamicRevision, origin) ||
            isBucketDirty(FeatureBucket.PARTICLES, scene.particleRevision, origin) ||
            isBucketDirty(FeatureBucket.VIEWER, scene.viewerRevision, origin)

    /** Rebuilds what changed in [scene] into [batch]; true when GPU memory ran out before everything was built. */
    fun sync(
        commandBuffer: VkCommandBuffer, scene: FeatureScene, origin: Long, batch: BlasBatch,
        committedFeatures: List<FeatureInstance>?,
    ): Boolean {
        refitSources.clear()
        try {
            syncStatic(commandBuffer, scene, batch)
            updateBucket(commandBuffer, FeatureBucket.DYNAMIC, scene.dynamicRevision, origin, batch, committedFeatures) {
                scene.appendDynamic(it)
            }
            updateBucket(commandBuffer, FeatureBucket.PARTICLES, scene.particleRevision, origin, batch, committedFeatures) {
                scene.appendParticles(it)
            }
            updateBucket(commandBuffer, FeatureBucket.VIEWER, scene.viewerRevision, origin, batch, committedFeatures) {
                scene.appendViewer(it)
            }
        } catch (failure: GpuMemoryExhaustedException) {
            resources.reportPressure(failure)
            return true
        }
        return false
    }

    /**
     * The TLAS entries for this frame: every visible static section, then one entry per bucket. An empty or hidden
     * bucket keeps its entry, pointing at [placeholderAddress] with no mask, so the TLAS can still be updated in place.
     */
    fun instances(scene: FeatureScene, origin: Long, worldFeaturesVisible: Boolean, selfMode: SelfMode,
        placeholderAddress: Long): List<FeatureInstance> {
        val instances = ArrayList<FeatureInstance>(staticBlases.size + FeatureBucket.entries.size)
        if (worldFeaturesVisible) {
            val iter = staticBlases.long2ObjectEntrySet().fastIterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val blas = entry.value
                instances += FeatureInstance(entry.longKey, TerrainLayout.TERRAIN_MASK, blas.address, blas.recordsAddress,
                    blas.geometries, lightBase = scene.staticLightBase(entry.longKey))
            }
        }
        val worldMask = if (worldFeaturesVisible) TerrainLayout.TERRAIN_MASK else 0
        val bodyMask = when (selfMode) {
            SelfMode.HIDDEN -> 0
            SelfMode.FULL -> TerrainLayout.TERRAIN_MASK
            SelfMode.LIGHTING_ONLY -> TerrainLayout.VIEWER_MASK
        }
        for (bucket in FeatureBucket.entries) {
            val mask = if (bucket == FeatureBucket.VIEWER) bodyMask else worldMask
            val slot = state(bucket).slot
            instances += if (slot != null && mask != 0) FeatureInstance(slot, origin, mask)
                else FeatureInstance(origin, 0, placeholderAddress, 0L, emptyList())
        }
        return instances
    }

    fun markSubmitted(token: CompletionToken) {
        for (bucket in buckets) bucket.slot?.use?.mark(token)
        poseExpander?.retireSubmitted(token)
    }

    /** Closes the static BLASes that were replaced once the GPU is past [token]. */
    fun retire(token: CompletionToken) {
        for (blas in retiredStatic) resources.context.retire(token) { blas.close() }
        retiredStatic.clear()
    }

    /** Forgets every bucket BLAS after a failed frame, whose builds may never have been recorded, so none is refit from. */
    fun discardBuckets() {
        for (bucket in buckets) {
            bucket.slot = null
            bucket.revision = 0L
            bucket.origin = Long.MIN_VALUE
        }
    }

    fun forgetShapes() {
        poseExpander?.forgetShapes()
    }

    override fun close() {
        poseExpander?.close()
        discardBuckets()
        ring.forEach(DynamicBlasSlot::close)
        ring.clear()
        staticBlases.clear()
        retiredStatic.clear()
    }

    private fun state(bucket: FeatureBucket): BucketState = buckets[bucket.ordinal]

    private fun isBucketDirty(bucket: FeatureBucket, sceneRevision: Long, origin: Long): Boolean {
        val current = state(bucket)
        if (current.revision != sceneRevision) return true
        return current.slot != null && current.origin != origin
    }

    private fun setBucket(bucket: FeatureBucket, slot: DynamicBlasSlot?, revision: Long, origin: Long) {
        val current = state(bucket)
        current.slot = slot
        current.revision = revision
        current.origin = origin
    }

    /** Rebuilds only the static sections whose capture version changed; each section is its own TLAS instance. */
    private fun syncStatic(commandBuffer: VkCommandBuffer, scene: FeatureScene, batch: BlasBatch) {
        if (scene.staticRevision == syncedStaticRevision) return
        val stale = staticBlases.long2ObjectEntrySet().fastIterator()
        while (stale.hasNext()) {
            val entry = stale.next()
            val blas = entry.value
            if (scene.staticVersion(entry.longKey) == blas.version) continue
            stale.remove()
            staticTriangleCount -= blas.triangleCount
            retiredStatic += blas
        }
        scene.forEachStaticSection { sectionKey, version, stream ->
            if (staticBlases.containsKey(sectionKey)) return@forEachStaticSection
            try {
                geometry.addStream(stream)
                val packet = geometry.pack(sectionKey) ?: return@forEachStaticSection
                val built = buildStatic(commandBuffer, packet, version, batch)
                staticBlases.put(sectionKey, built)
                staticTriangleCount += built.triangleCount
            } finally {
                geometry.clear()
            }
        }
        syncedStaticRevision = scene.staticRevision
    }

    private fun updateBucket(
        commandBuffer: VkCommandBuffer, bucket: FeatureBucket, revision: Long, origin: Long, batch: BlasBatch,
        committedFeatures: List<FeatureInstance>?, append: (FeatureGeometryGroups) -> Unit,
    ) {
        if (!isBucketDirty(bucket, revision, origin)) return
        val previous = state(bucket).slot
        setBucket(bucket, null, revision, origin)
        val built = try {
            append(geometry)
            geometry.pack(origin)?.let { buildDynamic(commandBuffer, it, batch, committedFeatures, previous) }
        } finally {
            geometry.clear()
        }
        setBucket(bucket, built, revision, origin)
    }

    private fun buildStatic(commandBuffer: VkCommandBuffer, packet: FeatureBuildPacket, version: Long,
        batch: BlasBatch): StaticFeatureBlas {
        val sizing = querySizing(packet.geometries, BlasKind.STATIC_FEATURE)
        return closingOnFailure { owned ->
            val records = resources.records.allocate(maxOf(packet.recordBytes, TriangleRecord.BYTES.toLong()),
                TriangleRecord.DEVICE_ALIGNMENT).also(owned::add)
            val created = resources.createBlas(resources.blasStorage, sizing.storageBytes, owned)
            stageUploads(commandBuffer, packet, records.handle, records.deviceAddress(),
                BlasKind.STATIC_FEATURE, sizing, created.acceleration.handle(), batch)
            StaticFeatureBlas(created.acceleration, created.storage, records, packet.geometries, version,
                resources.blases::remove).also(resources.blases::add)
        }
    }

    private fun buildDynamic(commandBuffer: VkCommandBuffer, packet: FeatureBuildPacket, batch: BlasBatch,
        committedFeatures: List<FeatureInstance>?, previous: DynamicBlasSlot?): DynamicBlasSlot {
        val refitFrom = previous?.takeIf { it.layout == packet.layout }?.also(refitSources::add)
        val sizing = querySizing(packet.geometries, BlasKind.DYNAMIC_FEATURE)
        val blasSlot = acquire(
            sizing.storageBytes,
            maxOf(packet.recordBytes, TriangleRecord.BYTES.toLong()),
            committedFeatures,
        )
        stageUploads(commandBuffer, packet, blasSlot.records.handle(), blasSlot.recordsAddress,
            BlasKind.DYNAMIC_FEATURE, sizing, blasSlot.handle, batch, refitFrom?.handle ?: VK10.VK_NULL_HANDLE)
        blasSlot.layout = packet.layout
        return blasSlot
    }

    private fun querySizing(geometries: List<BlasGeometry>, kind: BlasKind): BlasSizing {
        val stack = resources.buildStack.ofAtLeast(triangleBlasSizingStackBytes(geometries.size))
        return BlasSizer.querySizing(geometries, kind, stack = stack)
    }

    private fun stageUploads(
        commandBuffer: VkCommandBuffer, packet: FeatureBuildPacket,
        recordsHandle: Long, recordsAddress: Long, kind: BlasKind,
        sizing: BlasSizing, targetHandle: Long, batch: BlasBatch, refitSource: Long = VK10.VK_NULL_HANDLE,
    ) {
        val scratch = resources.transient.allocate(sizing.scratchBytes, resources.scratchAlignment).address
        val positions = resources.transient.allocate(packet.vertexBytes, Float.SIZE_BYTES.toLong())
        val pose = if (packet.posePlans.isEmpty() && packet.particlePlan == null) null else {
            val expander = poseExpander ?: GpuPoseExpander(resources.context).also { poseExpander = it }
            batch.poseExpander = expander
            expander.stage(
                command = commandBuffer,
                plans = packet.posePlans,
                positionsAddress = positions.address,
                recordsAddress = recordsAddress,
                uploadTransient = { size, fill ->
                    resources.uploadTransient(commandBuffer, size, GpuPoseExpander.INPUT_ALIGNMENT, fill)
                },
                stageToBuffer = { target, dstOffset, size, fill ->
                    resources.upload(commandBuffer, target, dstOffset, size, fill)
                },
                particlePlan = packet.particlePlan,
            )
        }
        packet.writeCpuUploads(
            vertices = { offset, size, write ->
                resources.upload(commandBuffer, positions.buffer.handle(), positions.offset + offset, size) {
                    write(it.asFloatBuffer())
                }
            },
            records = { offset, size, write ->
                resources.upload(commandBuffer, recordsHandle, offset, size) { write(it.asIntBuffer()) }
            },
        )
        batch += BlasBuild(kind, TriangleBlasBuild(targetHandle, packet.geometries, positions.address, scratch, kind.flags,
            refitSource = refitSource), pose = pose)
        resources.frame.featureBlases++
    }

    private fun acquire(storageBytes: Long, recordBytes: Long, committedFeatures: List<FeatureInstance>?): DynamicBlasSlot {
        val completed = resources.context.completedToken()
        var best: DynamicBlasSlot? = null
        var replaceIndex = -1
        for (index in 0 until ring.size) {
            val candidate = ring[index]
            if (buckets.any { it.slot === candidate } || refitSources.any { it === candidate }) continue
            if (committedFeatures != null && committedFeatures.any { it.slot === candidate }) continue
            if (candidate.use.isBusy(completed)) continue
            if (candidate.storageCapacity >= storageBytes && candidate.recordsCapacity >= recordBytes) {
                if (best == null || candidate.storageCapacity + candidate.recordsCapacity < best.storageCapacity + best.recordsCapacity) {
                    best = candidate
                }
            } else if (replaceIndex < 0) {
                replaceIndex = index
            }
        }
        if (best != null) return best
        val previous = if (replaceIndex >= 0) ring[replaceIndex] else null
        val nextStorage =
            VulkanMemory.nextPowerOfTwo(maxOf(storageBytes, previous?.storageCapacity ?: 0L, AS_STORAGE_ALIGNMENT))
        val nextRecords =
            VulkanMemory.nextPowerOfTwo(maxOf(recordBytes, previous?.recordsCapacity ?: 0L, TriangleRecord.DEVICE_ALIGNMENT))
        val created = createSlot(nextStorage, nextRecords)
        if (replaceIndex >= 0) ring.set(replaceIndex, created).close() else ring.add(created)
        return created
    }

    private fun createSlot(storageBytes: Long, recordBytes: Long): DynamicBlasSlot {
        val device = resources.device
        return closingOnFailure { owned ->
            val storage = DeviceBuffer.createDeviceLocal(device, storageBytes, resources.blasUsage, deviceAddress = true)
                .also(owned::add)
            val acceleration = AccelerationStructure.create(device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                .also(owned::add)
            val records = DeviceBuffer.createDeviceLocal(device, recordBytes, resources.recordUsage, deviceAddress = true)
                .also(owned::add)
            DynamicBlasSlot(storageBytes, storage, acceleration, recordBytes, records, records.deviceAddress(device))
        }
    }

    companion object {
        val MAX_INSTANCES = FeatureBucket.entries.size
    }
}

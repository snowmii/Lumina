package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.engine.accel.AS_STORAGE_ALIGNMENT
import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.BlasBatch
import me.snowmii.lumina.engine.accel.BlasBuild
import me.snowmii.lumina.engine.accel.BlasKind
import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.PooledBlas
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.closingOnFailure
import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.engine.accel.terrain.stageSectionBlas
import me.snowmii.lumina.engine.gi.StaticLightArena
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
import java.util.BitSet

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

internal class StillBlas(
    val key: Long,
    acceleration: AccelerationStructure,
    storage: GpuBufferPool.Slice,
    records: GpuBufferPool.Slice,
    geometries: List<BlasGeometry>,
    val lightBase: Int,
    onClose: (PooledBlas) -> Unit,
) : PooledBlas(acceleration, storage, records, geometries, onClose) {
    var slot = -1
}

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
 * Builds the BLASes of entities, block entities and particles: one BLAS per still section, landed through the
 * section landing step and kept in dense slots like terrain, plus a ring of reusable BLASes for the dynamic, particle
 * and viewer buckets. A bucket drawn by the same objects as its previous BLAS, with the same layout, is refit from
 * it; any other change rebuilds it.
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
    private val stillBlases = Long2ObjectOpenHashMap<StillBlas>()
    private val stillSlots = ArrayList<StillBlas>()
    private val retiredStill = ArrayList<StillBlas>()
    /** Still slots whose row changed since the last committed TLAS. */
    val stillChanged = BitSet()
    val stillCount: Int get() = stillSlots.size

    fun stillSlot(slot: Int): StillBlas = stillSlots[slot]

    val stillTriangleCount: Int get() = stillBlases.values.sumOf { it.triangleCount }

    val dynamicTriangleCount: Int
        get() = (state(FeatureBucket.DYNAMIC).slot?.triangleCount ?: 0) +
            (state(FeatureBucket.PARTICLES).slot?.triangleCount ?: 0)

    val viewerTriangleCount: Int
        get() = state(FeatureBucket.VIEWER).slot?.triangleCount ?: 0

    /** TLAS entries this frame can need: every still section, landed or pending, and one per bucket. */
    fun instanceCapacity(scene: FeatureScene): Int = stillBlases.size + scene.stillPackets.size + MAX_INSTANCES

    fun hasChanges(scene: FeatureScene, origin: Long): Boolean =
        scene.stillPackets.isNotEmpty() ||
            isBucketDirty(FeatureBucket.DYNAMIC, scene.dynamicRevision, origin) ||
            isBucketDirty(FeatureBucket.PARTICLES, scene.particleRevision, origin) ||
            isBucketDirty(FeatureBucket.VIEWER, scene.viewerRevision, origin)

    /** Rebuilds what changed in [scene] into [batch]; true when GPU memory ran out before everything was built. */
    fun sync(
        commandBuffer: VkCommandBuffer, scene: FeatureScene, origin: Long, batch: BlasBatch,
        committedFeatures: List<FeatureInstance>?, lights: StaticLightArena,
    ): Boolean {
        refitSources.clear()
        try {
            landStill(commandBuffer, scene, batch, lights)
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
     * The TLAS entries of the buckets, one each. An empty or hidden bucket keeps its entry, pointing at
     * [placeholderAddress] with no mask, so the TLAS can still be updated in place.
     */
    fun instances(origin: Long, worldFeaturesVisible: Boolean, selfMode: SelfMode,
        placeholderAddress: Long): List<FeatureInstance> {
        val instances = ArrayList<FeatureInstance>(FeatureBucket.entries.size)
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

    /** Closes the still BLASes that were replaced once the GPU is past [token]. */
    fun retire(token: CompletionToken) {
        for (blas in retiredStill) resources.context.retire(token) { blas.close() }
        retiredStill.clear()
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
        stillBlases.clear()
        stillSlots.clear()
        stillChanged.clear()
        retiredStill.clear()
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

    /** Lands every pending still packet; a packet that does not fit in memory stays pending for the next frame. */
    private fun landStill(commandBuffer: VkCommandBuffer, scene: FeatureScene, batch: BlasBatch, lights: StaticLightArena) {
        val pending = scene.stillPackets.long2ObjectEntrySet().fastIterator()
        while (pending.hasNext()) {
            val packet = pending.next().value
            val key = packet.key
            val landed = if (packet.empty) {
                lights.replace(key, packet.lights)
                packet.close()
                null
            } else {
                lights.planOrdinals(key, packet.lights)?.let(packet::remapEmitters)
                closingOnFailure { owned ->
                    val staged = resources.stageSectionBlas(commandBuffer, packet, resources.blasStorage, owned)
                    batch += staged.build
                    StillBlas(key, staged.acceleration, staged.storage, staged.records, packet.geometries,
                        lights.replace(key, packet.lights), resources.blases::remove).also(resources.blases::add)
                }.also {
                    resources.closeAfterCopy(packet)
                    resources.frame.featureBlases++
                }
            }
            pending.remove()
            val replaced = if (landed == null) stillBlases.remove(key) else stillBlases.put(key, landed)
            replaced?.let(retiredStill::add)
            placeStill(replaced, landed)
        }
    }

    /** Puts [landed] in [replaced]'s slot or a new one; with nothing landed, the last slot fills [replaced]'s. */
    private fun placeStill(replaced: StillBlas?, landed: StillBlas?) {
        val slot = replaced?.slot ?: stillSlots.size
        when {
            landed != null -> {
                landed.slot = slot
                if (slot == stillSlots.size) stillSlots += landed else stillSlots[slot] = landed
            }
            replaced != null -> {
                val last = stillSlots.removeAt(stillSlots.lastIndex)
                if (last !== replaced) {
                    last.slot = slot
                    stillSlots[slot] = last
                }
            }
            else -> return
        }
        stillChanged.set(slot)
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

    private fun buildDynamic(commandBuffer: VkCommandBuffer, packet: FeatureBuildPacket, batch: BlasBatch,
        committedFeatures: List<FeatureInstance>?, previous: DynamicBlasSlot?): DynamicBlasSlot {
        val refitFrom = previous?.takeIf { packet.layout.canRefit(it.layout) }?.also(refitSources::add)
        val kind = BlasKind.DYNAMIC_FEATURE
        val stack = resources.buildStack.ofAtLeast(triangleBlasSizingStackBytes(packet.geometries.size))
        val sizing = BlasSizer.querySizing(packet.geometries, kind, stack = stack)
        val blasSlot = acquire(
            sizing.storageBytes,
            maxOf(packet.recordBytes, TriangleRecord.BYTES.toLong()),
            committedFeatures,
        )
        val recordsHandle = blasSlot.records.handle()
        val recordsAddress = blasSlot.recordsAddress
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
        batch += BlasBuild(kind, TriangleBlasBuild(blasSlot.handle, packet.geometries, positions.address, scratch, kind.flags,
            refitSource = refitFrom?.handle ?: VK10.VK_NULL_HANDLE), pose = pose)
        resources.frame.featureBlases++
        blasSlot.layout = packet.layout
        return blasSlot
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

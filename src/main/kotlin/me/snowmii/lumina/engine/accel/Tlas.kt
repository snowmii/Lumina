package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.features.FeatureInstance
import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.buildTlas
import me.snowmii.lumina.vk.accel.tlasSizes
import me.snowmii.lumina.vk.commands.GpuUse
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import net.minecraft.core.SectionPos
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkAccelerationStructureInstanceKHR as Instance
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.util.BitSet

private const val TLAS_BUILD_FLAGS = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
    AS.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR
private const val AXES = 3
private const val TRANSFORM_COLUMNS = AXES + 1
private const val CUSTOM_INDEX_BITS = 24
private val TRANSFORM = Instance.TRANSFORM
private val REFERENCE = Instance.ACCELERATIONSTRUCTUREREFERENCE
private val SBT_OFFSET_AND_FLAGS = REFERENCE - Int.SIZE_BYTES
private val CUSTOM_INDEX_AND_MASK = SBT_OFFSET_AND_FLAGS - Int.SIZE_BYTES

/** One TLAS with the instance and geometry-table buffers it reads; the ring hands out whichever the GPU is done with. */
internal class TlasSlot(
    val capacity: Int,
    private val storage: DeviceBuffer,
    val tlas: AccelerationStructure,
    val instances: DeviceBuffer,
    val instancesAddress: Long,
    val geometryTable: DeviceBuffer,
    private val scratch: DeviceBuffer,
    val scratchAddress: Long,
) : AutoCloseable {
    var origin = Long.MIN_VALUE
    var needsFullInit = true
    val dirtySlots = BitSet()
    var count = 0
    var terrainCount = 0
    var worldFeaturesVisible = true
    var selfMode = SelfMode.LIGHTING_ONLY
    var sceneRevision = 0L
    var metadataBytes = 0L
    var features: List<FeatureInstance> = emptyList()
    val use = GpuUse()

    fun markUsed(token: CompletionToken) {
        use.mark(token)
        for (feature in features) feature.slot?.use?.mark(token)
    }

    override fun close() {
        tlas.close()
        storage.close()
        instances.close()
        geometryTable.close()
        scratch.close()
    }
}

internal class TlasRing(private val resources: AccelResources) : AutoCloseable {
    private val slots = ArrayList<TlasSlot>()

    /** A slot of at least [capacity] that the GPU is finished with, preferring one already holding [origin]. */
    fun acquire(capacity: Int, origin: Long, committed: TlasSlot?): TlasSlot {
        val completed = resources.context.completedToken()
        var index = -1
        var reusable: TlasSlot? = null
        for ((candidateIndex, candidate) in slots.withIndex()) {
            if (candidate === committed || candidate.use.isBusy(completed)) continue
            if (candidate.capacity >= capacity) {
                if (!candidate.needsFullInit && candidate.origin == origin) return candidate
                if (reusable == null) reusable = candidate
            } else if (index < 0) index = candidateIndex
        }
        if (reusable != null) return reusable
        val previous = if (index >= 0) slots[index] else null
        val slot = create(maxOf(capacity, previous?.capacity ?: 0))
        if (index >= 0) slots.set(index, slot).close() else slots += slot
        return slot
    }

    fun markChanged(changed: BitSet) {
        if (changed.isEmpty) return
        for (slot in slots) if (!slot.needsFullInit) slot.dirtySlots.or(changed)
    }

    fun invalidateAll() {
        for (slot in slots) {
            slot.needsFullInit = true
            slot.dirtySlots.clear()
        }
    }

    private fun create(capacity: Int): TlasSlot {
        val device = resources.device
        val geometryCapacity = capacity.toLong() * TerrainLayout.TERRAIN_GEOMETRIES_PER_SLOT
        check(geometryCapacity <= TerrainLayout.INSTANCE_CUSTOM_INDEX_COUNT) {
            "Terrain geometry table exceeds the Vulkan instance custom index range"
        }
        val sizes = tlasSizes(device, capacity, TLAS_BUILD_FLAGS)
        val scratchBytes = maxOf(sizes.buildScratch, sizes.updateScratch)
        return closingOnFailure { owned ->
            val storage = DeviceBuffer.createDeviceLocal(device, sizes.structure,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true).also(owned::add)
            val tlas = AccelerationStructure.create(device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .also(owned::add)
            val instances = DeviceBuffer.createDeviceLocal(device, capacity * TerrainLayout.INSTANCE_BYTES,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true).also(owned::add)
            val table = DeviceBuffer.createDeviceLocal(device, geometryCapacity * TerrainLayout.GEOMETRY_RECORD_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false).also(owned::add)
            val scratch = DeviceBuffer.createDeviceLocal(device, scratchBytes + resources.scratchAlignment,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true).also(owned::add)
            TlasSlot(
                capacity, storage, tlas, instances, instances.deviceAddress(device), table, scratch,
                VulkanMemory.alignUp(scratch.deviceAddress(device), resources.scratchAlignment),
            )
        }
    }

    override fun close() {
        slots.forEach(TlasSlot::close)
        slots.clear()
    }
}

/** Writes the instances and geometry table the shaders read, then builds (or updates) the TLAS over them. */
internal class TlasWriter(
    private val resources: AccelResources,
    private val beforeMetadataAllocation: (() -> Unit)?,
) {
    fun write(
        commandBuffer: VkCommandBuffer, sections: TerrainSections, anchor: StationaryWorldAnchor,
        proxyAddress: Long, slot: TlasSlot, features: List<FeatureInstance>,
        updateSourceTlas: Long = VK10.VK_NULL_HANDLE,
    ) {
        val terrainCount = sections.instanceCount
        val count = terrainCount + features.size
        val origin = SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ)
        val rewriteTerrain = slot.needsFullInit || slot.origin != origin
        slot.metadataBytes = 0L
        val firstDirty = slot.dirtySlots.nextSetBit(0)
        val writesTerrain = terrainCount > 0 && (rewriteTerrain || firstDirty in 0 until terrainCount)
        if (writesTerrain || features.isNotEmpty()) {
            LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
                slot.metadataBytes = writeMetadata(commandBuffer, sections, anchor, proxyAddress, slot, rewriteTerrain, features)
            }
        }
        resources.frame.tlasMetadataBytes += slot.metadataBytes
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_TLAS).use {
            commandBuffer.buildTlas(
                slot.tlas.handle(), slot.instancesAddress, count, slot.scratchAddress, TLAS_BUILD_FLAGS, updateSourceTlas,
            )
            commandBuffer.barrierAfterAccelerationStructureBuild()
        }
        slot.count = count
        slot.terrainCount = terrainCount
    }

    private inline fun forEachTerrainRun(slot: TlasSlot, terrainCount: Int, full: Boolean,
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

    private fun writeMetadata(commandBuffer: VkCommandBuffer, sections: TerrainSections, anchor: StationaryWorldAnchor,
        proxyAddress: Long, slot: TlasSlot, rewriteTerrain: Boolean, features: List<FeatureInstance>): Long {
        val terrainCount = sections.instanceCount
        var terrainWrites = 0
        var copyCount = 0
        forEachTerrainRun(slot, terrainCount, rewriteTerrain) { first, end ->
            terrainWrites += end - first
            copyCount++
        }
        if (features.isNotEmpty()) copyCount++
        val instanceCount = terrainWrites + features.size
        val instances = resources.staging.allocate(instanceCount * TerrainLayout.INSTANCE_BYTES, Long.SIZE_BYTES.toLong())
        beforeMetadataAllocation?.invoke()
        val table = resources.staging.allocate(instanceCount * TerrainLayout.TERRAIN_GEOMETRY_BYTES, Long.SIZE_BYTES.toLong())
        val stackBytes = 2 * (copyCount * VkBufferCopy.SIZEOF + VkBufferCopy.ALIGNOF)
        resources.buildStack.ofAtLeast(stackBytes).push().use { stack ->
            val instanceCopies = VkBufferCopy.malloc(copyCount, stack)
            val tableCopies = VkBufferCopy.malloc(copyCount, stack)
            val writer = MetadataWriter(instances.mapped(), table.mapped(), anchor)
            var copy = 0
            forEachTerrainRun(slot, terrainCount, rewriteTerrain) { first, end ->
                val length = end - first
                instanceCopies[copy].srcOffset(instances.offset + writer.count * TerrainLayout.INSTANCE_BYTES)
                    .dstOffset(first * TerrainLayout.INSTANCE_BYTES).size(length * TerrainLayout.INSTANCE_BYTES)
                tableCopies[copy].srcOffset(table.offset + writer.count * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    .dstOffset(first * TerrainLayout.TERRAIN_GEOMETRY_BYTES).size(length * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                for (index in first until end) writeTerrain(sections, writer, proxyAddress, index)
                copy++
            }
            if (features.isNotEmpty()) {
                instanceCopies[copy].srcOffset(instances.offset + writer.count * TerrainLayout.INSTANCE_BYTES)
                    .dstOffset(terrainCount * TerrainLayout.INSTANCE_BYTES).size(features.size * TerrainLayout.INSTANCE_BYTES)
                tableCopies[copy].srcOffset(table.offset + writer.count * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    .dstOffset(terrainCount * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                    .size(features.size * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
                for ((index, feature) in features.withIndex()) {
                    writer.append(feature.key, feature.address,
                        TerrainLayout.terrainGeometryIndex(terrainCount + index) or TerrainLayout.FEATURE_CUSTOM_INDEX_FLAG,
                        feature.mask, feature.geometries, feature.recordsAddress, feature.lightBase)
                }
            }
            commandBuffer.copyBuffer(instances.buffer.handle(), slot.instances.handle(), instanceCopies)
            commandBuffer.copyBuffer(table.buffer.handle(), slot.geometryTable.handle(), tableCopies)
        }
        commandBuffer.barrierAfterTransfer()
        return instances.size + table.size
    }

    private fun writeTerrain(sections: TerrainSections, writer: MetadataWriter, proxyAddress: Long, index: Int) {
        val section = requireNotNull(sections.slot(index))
        val blas = section.blas
        val mask = when {
            blas == null -> TerrainLayout.PROXY_MASK
            blas.glass -> TerrainLayout.TERRAIN_MASK or TerrainLayout.GLASS_MASK
            else -> TerrainLayout.TERRAIN_MASK
        }
        writer.append(section.key, blas?.address ?: proxyAddress, TerrainLayout.terrainGeometryIndex(index), mask,
            blas?.geometries, blas?.recordsAddress ?: 0L, section.lightBase)
    }

    /** Fills consecutive instance and geometry-table slots in staged memory, in the layout the shaders and the TLAS build read. */
    private class MetadataWriter(
        private val instances: ByteBuffer,
        private val table: ByteBuffer,
        private val anchor: StationaryWorldAnchor,
    ) {
        var count = 0
            private set

        fun append(key: Long, blasAddress: Long, geometryIndex: Int, mask: Int,
            geometries: List<BlasGeometry>?, recordsAddress: Long, lightBase: Int) {
            writeInstance(count * TerrainLayout.INSTANCE_BYTES.toInt(), key, blasAddress, geometryIndex, mask)
            writeGeometries(count * TerrainLayout.TERRAIN_GEOMETRY_BYTES.toInt(), geometries.orEmpty(), recordsAddress, lightBase)
            count++
        }

        private fun writeInstance(start: Int, key: Long, blasAddress: Long, geometryIndex: Int, mask: Int) {
            val x = (SectionPos.sectionToBlockCoord(SectionPos.x(key)) - anchor.blockX).toFloat()
            val y = (SectionPos.sectionToBlockCoord(SectionPos.y(key)) - anchor.blockY).toFloat()
            val z = (SectionPos.sectionToBlockCoord(SectionPos.z(key)) - anchor.blockZ).toFloat()
            for (row in 0 until AXES) {
                for (column in 0 until AXES) {
                    instances.putFloat(start + TRANSFORM + (row * TRANSFORM_COLUMNS + column) * Float.SIZE_BYTES,
                        if (row == column) 1f else 0f)
                }
                instances.putFloat(start + TRANSFORM + (row * TRANSFORM_COLUMNS + AXES) * Float.SIZE_BYTES,
                    when (row) { 0 -> x; 1 -> y; else -> z })
            }
            instances.putInt(start + CUSTOM_INDEX_AND_MASK, geometryIndex or (mask shl CUSTOM_INDEX_BITS))
            instances.putInt(start + SBT_OFFSET_AND_FLAGS, 0)
            instances.putLong(start + REFERENCE, blasAddress)
        }

        private fun writeGeometries(start: Int, geometries: List<BlasGeometry>, baseAddress: Long, lightBase: Int) {
            check(geometries.size <= TerrainLayout.TERRAIN_GEOMETRIES_PER_SLOT)
            var recordsAddress = baseAddress
            for ((index, geometry) in geometries.withIndex()) {
                val record = start + index * TerrainLayout.GEOMETRY_RECORD_BYTES.toInt()
                table.putLong(record + TerrainLayout.GEOMETRY_TRIANGLES_OFFSET.toInt(), recordsAddress)
                table.putInt(record + TerrainLayout.GEOMETRY_TEXTURE_INDEX_OFFSET.toInt(), geometry.textureIndex)
                table.putInt(record + TerrainLayout.GEOMETRY_LIGHT_BASE_OFFSET.toInt(), lightBase)
                table.putInt(record + TerrainLayout.GEOMETRY_QUAD_COUNT_OFFSET.toInt(), geometry.quadCount)
                table.putInt(record + TerrainLayout.GEOMETRY_FLAGS_OFFSET.toInt(), geometry.flags)
                recordsAddress += geometry.recordBytes
            }
            val end = start + TerrainLayout.TERRAIN_GEOMETRY_BYTES.toInt()
            for (position in start + geometries.size * TerrainLayout.GEOMETRY_RECORD_BYTES.toInt() until end step Long.SIZE_BYTES) {
                table.putLong(position, 0L)
            }
        }
    }
}

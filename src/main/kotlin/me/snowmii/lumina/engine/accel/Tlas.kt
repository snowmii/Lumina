package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.features.FeatureBlases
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
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.KHRRayTracingPipeline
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
private const val ROW_WORD = AXES * Int.SIZE_BYTES
private const val ROW_BLAS = ROW_WORD + Int.SIZE_BYTES
private const val ROW_GEOMETRIES = ROW_BLAS + Long.SIZE_BYTES
private const val ROW_BYTES = ROW_GEOMETRIES + TerrainLayout.TERRAIN_GEOMETRY_BYTES.toInt()
private const val INSTANCE_PASS_SHADER = "assets/lumina/shaders/tlas_instances.spv"
private const val INSTANCE_PASS_PUSH_BYTES = 4 * Long.SIZE_BYTES + 6 * Int.SIZE_BYTES
private const val INSTANCE_PASS_GROUP = 64
private const val TLAS_CONSUMER_STAGES = AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or
    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR

/** One TLAS with the instance and geometry-table buffers it reads; the ring hands out whichever the GPU is done with. */
internal class TlasSlot(
    val capacity: Int,
    private val storage: DeviceBuffer,
    val tlas: AccelerationStructure,
    val instances: DeviceBuffer,
    val instancesAddress: Long,
    val geometryTable: DeviceBuffer,
    val geometryTableAddress: Long,
    private val scratch: DeviceBuffer,
    val scratchAddress: Long,
) : AutoCloseable {
    var origin = Long.MIN_VALUE
    var count = 0
    var terrainCount = 0
    var worldFeaturesVisible = true
    var selfMode = SelfMode.LIGHTING_ONLY
    var sceneRevision = 0L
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

    /** A slot of at least [capacity] that the GPU is finished with. */
    fun acquire(capacity: Int, committed: TlasSlot?): TlasSlot {
        val completed = resources.context.completedToken()
        var index = -1
        for ((candidateIndex, candidate) in slots.withIndex()) {
            if (candidate === committed || candidate.use.isBusy(completed)) continue
            if (candidate.capacity >= capacity) return candidate
            if (index < 0) index = candidateIndex
        }
        val previous = if (index >= 0) slots[index] else null
        val slot = create(maxOf(capacity, previous?.capacity ?: 0))
        if (index >= 0) slots.set(index, slot).close() else slots += slot
        return slot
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
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true).also(owned::add)
            val scratch = DeviceBuffer.createDeviceLocal(device, scratchBytes + resources.scratchAlignment,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true).also(owned::add)
            TlasSlot(
                capacity, storage, tlas, instances, instances.deviceAddress(device), table, table.deviceAddress(device),
                scratch, VulkanMemory.alignUp(scratch.deviceAddress(device), resources.scratchAlignment),
            )
        }
    }

    override fun close() {
        slots.forEach(TlasSlot::close)
        slots.clear()
    }
}

/**
 * One row per slot, kept on the GPU across frames: the section's block origin, the instance word, the BLAS and its
 * geometry-table entries. Only rows whose slot changed are uploaded.
 */
internal class SlotRows(private val resources: AccelResources) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var capacity = 0
    private var rewriteAll = true
    var address = 0L
        private set

    fun invalidate() {
        rewriteAll = true
    }

    fun hasWrites(count: Int, changed: BitSet): Boolean =
        count > 0 && (rewriteAll || changed.nextSetBit(0) in 0 until count)

    /** Uploads the rows below [count] set in [changed], or all of them after [invalidate]; returns the bytes staged. */
    fun write(commandBuffer: VkCommandBuffer, count: Int, changed: BitSet,
        fill: (index: Int, rows: ByteBuffer, at: Int) -> Unit): Long {
        if (count > capacity) grow(commandBuffer, count)
        var rows = 0
        var runs = 0
        forEachRun(count, changed) { first, end ->
            rows += end - first
            runs++
        }
        if (rows > 0) {
            val staged = resources.staging.allocate(rows.toLong() * ROW_BYTES, Long.SIZE_BYTES.toLong())
            val mapped = staged.mapped()
            resources.buildStack.ofAtLeast(runs * VkBufferCopy.SIZEOF + VkBufferCopy.ALIGNOF).push().use { stack ->
                val copies = VkBufferCopy.malloc(runs, stack)
                var row = 0
                var run = 0
                forEachRun(count, changed) { first, end ->
                    copies[run++].srcOffset(staged.offset + row.toLong() * ROW_BYTES)
                        .dstOffset(first.toLong() * ROW_BYTES).size((end - first).toLong() * ROW_BYTES)
                    for (index in first until end) fill(index, mapped, row++ * ROW_BYTES)
                }
                commandBuffer.copyBuffer(staged.buffer.handle(), requireNotNull(buffer).handle(), copies)
            }
        }
        rewriteAll = false
        return rows.toLong() * ROW_BYTES
    }

    private inline fun forEachRun(count: Int, changed: BitSet, visit: (first: Int, end: Int) -> Unit) {
        if (count == 0) return
        if (rewriteAll) {
            visit(0, count)
            return
        }
        var first = changed.nextSetBit(0)
        while (first in 0 until count) {
            val end = minOf(changed.nextClearBit(first), count)
            visit(first, end)
            first = changed.nextSetBit(end)
        }
    }

    private fun grow(commandBuffer: VkCommandBuffer, count: Int) {
        val nextCapacity = Mth.smallestEncompassingPowerOfTwo(count)
        val grown = DeviceBuffer.createDeviceLocal(resources.device, nextCapacity.toLong() * ROW_BYTES,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true)
        buffer?.let { old ->
            if (!rewriteAll) {
                commandBuffer.copyBuffer(old.handle(), grown.handle(), capacity.toLong() * ROW_BYTES)
                commandBuffer.memoryBarrier(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            }
            resources.closeAfterCopy(old)
        }
        buffer = grown
        capacity = nextCapacity
        address = grown.deviceAddress(resources.device)
    }

    override fun close() {
        buffer?.close()
        buffer = null
        capacity = 0
    }
}

/**
 * Uploads the changed slot rows, expands every row into the TLAS slot's instances and geometry table on the GPU,
 * appends the feature buckets' entries, then builds (or updates) the TLAS over them.
 */
internal class TlasWriter(private val resources: AccelResources) : AutoCloseable {
    private val terrainRows = SlotRows(resources)
    private val stillRows = SlotRows(resources)
    private val instancePass =
        ComputePipeline.withPushConstants(resources.context, INSTANCE_PASS_SHADER, INSTANCE_PASS_PUSH_BYTES)

    fun invalidate() {
        terrainRows.invalidate()
        stillRows.invalidate()
    }

    fun write(
        commandBuffer: VkCommandBuffer, sections: TerrainSections, still: FeatureBlases, anchor: StationaryWorldAnchor,
        proxyAddress: Long, slot: TlasSlot, worldFeaturesVisible: Boolean, features: List<FeatureInstance>,
        updateSourceTlas: Long = VK10.VK_NULL_HANDLE,
    ) {
        val terrainCount = sections.instanceCount
        val stillCount = still.stillCount
        val rowCount = terrainCount + stillCount
        val count = rowCount + features.size
        val writesRows = terrainRows.hasWrites(terrainCount, sections.changed) ||
            stillRows.hasWrites(stillCount, still.stillChanged)
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
            if (writesRows) commandBuffer.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            )
            var bytes = terrainRows.write(commandBuffer, terrainCount, sections.changed) { index, rows, at ->
                putTerrainRow(sections, proxyAddress, index, rows, at)
            }
            bytes += stillRows.write(commandBuffer, stillCount, still.stillChanged) { index, rows, at ->
                val blas = still.stillSlot(index)
                rows.putRow(at, blas.key, TerrainLayout.FEATURE_CUSTOM_INDEX_FLAG or
                    (TerrainLayout.TERRAIN_MASK shl CUSTOM_INDEX_BITS), blas.address, blas.geometries,
                    blas.recordsAddress, blas.lightBase)
            }
            if (features.isNotEmpty()) bytes += writeFeatures(commandBuffer, anchor, slot, rowCount, features)
            if (writesRows) {
                commandBuffer.memoryBarrier(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT)
            }
            if (rowCount > 0) {
                expandRows(commandBuffer, anchor, slot, terrainCount, stillCount, worldFeaturesVisible)
            }
            commandBuffer.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, TLAS_CONSUMER_STAGES,
                VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR or VK10.VK_ACCESS_SHADER_READ_BIT,
            )
            resources.frame.tlasMetadataBytes += bytes
        }
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_TLAS).use {
            commandBuffer.buildTlas(
                slot.tlas.handle(), slot.instancesAddress, count, slot.scratchAddress, TLAS_BUILD_FLAGS, updateSourceTlas,
            )
            commandBuffer.barrierAfterAccelerationStructureBuild()
        }
        slot.count = count
        slot.terrainCount = terrainCount
    }

    private fun expandRows(commandBuffer: VkCommandBuffer, anchor: StationaryWorldAnchor, slot: TlasSlot,
        terrainCount: Int, stillCount: Int, worldFeaturesVisible: Boolean) = MemoryStack.stackPush().use { stack ->
        val push = stack.malloc(INSTANCE_PASS_PUSH_BYTES)
            .putLong(terrainRows.address)
            .putLong(stillRows.address)
            .putLong(slot.instancesAddress)
            .putLong(slot.geometryTableAddress)
            .putInt(SectionPos.sectionToBlockCoord(anchor.sectionX))
            .putInt(SectionPos.sectionToBlockCoord(anchor.sectionY))
            .putInt(SectionPos.sectionToBlockCoord(anchor.sectionZ))
            .putInt(terrainCount)
            .putInt(stillCount)
            .putInt(if (worldFeaturesVisible) 0 else TerrainLayout.FEATURE_CUSTOM_INDEX_FLAG)
            .flip()
        instancePass.bind(commandBuffer)
        commandBuffer.pushComputeConstants(instancePass.layout, push)
        commandBuffer.dispatchGroups(Mth.positiveCeilDiv(terrainCount + stillCount, INSTANCE_PASS_GROUP), 1)
    }

    private fun putTerrainRow(sections: TerrainSections, proxyAddress: Long, index: Int, rows: ByteBuffer, at: Int) {
        val section = requireNotNull(sections.slot(index))
        val blas = section.blas
        val mask = when {
            blas == null -> TerrainLayout.PROXY_MASK
            blas.glass -> TerrainLayout.TERRAIN_MASK or TerrainLayout.GLASS_MASK
            else -> TerrainLayout.TERRAIN_MASK
        }
        rows.putRow(at, section.key, mask shl CUSTOM_INDEX_BITS, blas?.address ?: proxyAddress, blas?.geometries.orEmpty(),
            blas?.recordsAddress ?: 0L, section.lightBase)
    }

    private fun writeFeatures(commandBuffer: VkCommandBuffer, anchor: StationaryWorldAnchor, slot: TlasSlot, first: Int,
        features: List<FeatureInstance>): Long {
        val instances = resources.staging.allocate(features.size * TerrainLayout.INSTANCE_BYTES, Long.SIZE_BYTES.toLong())
        val table = resources.staging.allocate(features.size * TerrainLayout.TERRAIN_GEOMETRY_BYTES, Long.SIZE_BYTES.toLong())
        val instanceBytes = instances.mapped()
        val tableBytes = table.mapped()
        for ((index, feature) in features.withIndex()) {
            val word = (TerrainLayout.terrainGeometryIndex(first + index) or TerrainLayout.FEATURE_CUSTOM_INDEX_FLAG) or
                (feature.mask shl CUSTOM_INDEX_BITS)
            instanceBytes.putInstance((index * TerrainLayout.INSTANCE_BYTES).toInt(), feature.key, anchor, word, feature.address)
            tableBytes.putGeometries((index * TerrainLayout.TERRAIN_GEOMETRY_BYTES).toInt(), feature.geometries,
                feature.recordsAddress, feature.lightBase)
        }
        commandBuffer.copyBuffer(instances.buffer.handle(), slot.instances.handle(), instances.size, instances.offset,
            first * TerrainLayout.INSTANCE_BYTES)
        commandBuffer.copyBuffer(table.buffer.handle(), slot.geometryTable.handle(), table.size, table.offset,
            first * TerrainLayout.TERRAIN_GEOMETRY_BYTES)
        return instances.size + table.size
    }

    override fun close() {
        instancePass.close()
        terrainRows.close()
        stillRows.close()
    }
}

private fun ByteBuffer.putRow(at: Int, key: Long, word: Int, blasAddress: Long, geometries: List<BlasGeometry>,
    recordsAddress: Long, lightBase: Int) {
    putInt(at, SectionPos.sectionToBlockCoord(SectionPos.x(key)))
    putInt(at + Int.SIZE_BYTES, SectionPos.sectionToBlockCoord(SectionPos.y(key)))
    putInt(at + 2 * Int.SIZE_BYTES, SectionPos.sectionToBlockCoord(SectionPos.z(key)))
    putInt(at + ROW_WORD, word)
    putLong(at + ROW_BLAS, blasAddress)
    putGeometries(at + ROW_GEOMETRIES, geometries, recordsAddress, lightBase)
}

private fun ByteBuffer.putInstance(at: Int, key: Long, anchor: StationaryWorldAnchor, word: Int, blasAddress: Long) {
    val offset = floatArrayOf(
        (SectionPos.sectionToBlockCoord(SectionPos.x(key)) - anchor.blockX).toFloat(),
        (SectionPos.sectionToBlockCoord(SectionPos.y(key)) - anchor.blockY).toFloat(),
        (SectionPos.sectionToBlockCoord(SectionPos.z(key)) - anchor.blockZ).toFloat(),
    )
    for (row in 0 until AXES) {
        for (column in 0 until AXES) {
            putFloat(at + TRANSFORM + (row * TRANSFORM_COLUMNS + column) * Float.SIZE_BYTES, if (row == column) 1f else 0f)
        }
        putFloat(at + TRANSFORM + (row * TRANSFORM_COLUMNS + AXES) * Float.SIZE_BYTES, offset[row])
    }
    putInt(at + CUSTOM_INDEX_AND_MASK, word)
    putInt(at + SBT_OFFSET_AND_FLAGS, 0)
    putLong(at + REFERENCE, blasAddress)
}

private fun ByteBuffer.putGeometries(at: Int, geometries: List<BlasGeometry>, baseAddress: Long, lightBase: Int) {
    check(geometries.size <= TerrainLayout.TERRAIN_GEOMETRIES_PER_SLOT)
    var recordsAddress = baseAddress
    for ((index, geometry) in geometries.withIndex()) {
        val record = at + index * TerrainLayout.GEOMETRY_RECORD_BYTES.toInt()
        putLong(record + TerrainLayout.GEOMETRY_TRIANGLES_OFFSET.toInt(), recordsAddress)
        putInt(record + TerrainLayout.GEOMETRY_TEXTURE_INDEX_OFFSET.toInt(), geometry.textureIndex)
        putInt(record + TerrainLayout.GEOMETRY_LIGHT_BASE_OFFSET.toInt(), lightBase)
        putInt(record + TerrainLayout.GEOMETRY_QUAD_COUNT_OFFSET.toInt(), geometry.quadCount)
        putInt(record + TerrainLayout.GEOMETRY_FLAGS_OFFSET.toInt(), geometry.flags)
        recordsAddress += geometry.recordBytes
    }
    val end = at + TerrainLayout.TERRAIN_GEOMETRY_BYTES.toInt()
    for (position in at + geometries.size * TerrainLayout.GEOMETRY_RECORD_BYTES.toInt() until end step Long.SIZE_BYTES) {
        putLong(position, 0L)
    }
}

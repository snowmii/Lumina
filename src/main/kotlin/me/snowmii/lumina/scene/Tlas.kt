package me.snowmii.lumina.scene

import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.scene.features.FeatureBlases
import me.snowmii.lumina.scene.terrain.SectionState
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.buildTlas
import me.snowmii.lumina.vk.accel.tlasSizes
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.util.BitSet

private const val TLAS_BUILD_FLAGS = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
    AS.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR
private const val CUSTOM_INDEX_BITS = 24
private const val ROW_WORD = 3 * Int.SIZE_BYTES
private const val ROW_BLAS = ROW_WORD + Int.SIZE_BYTES
private const val ROW_GEOM_COUNT = ROW_BLAS + Long.SIZE_BYTES
private const val ROW_GEOMETRIES = ROW_GEOM_COUNT + Long.SIZE_BYTES
private const val MAX_GEOMETRIES_PER_SLOT = 2
private const val ROW_BYTES = ROW_GEOMETRIES + MAX_GEOMETRIES_PER_SLOT * TerrainLayout.GEOMETRY_RECORD_BYTES.toInt()
private const val INSTANCE_PASS_SHADER = "assets/lumina/shaders/tlas_instances.spv"
private const val INSTANCE_PASS_PUSH_BYTES = 4 * Long.SIZE_BYTES + 6 * Int.SIZE_BYTES
private const val INSTANCE_PASS_GROUP = 64

internal data class PublishedKey(
    val origin: Long,
    val worldFeaturesVisible: Boolean,
    val selfMode: SelfMode,
    val featureTextureRevision: Long,
)

internal class TlasSlot(
    val capacity: Int,
    val geomCapacity: Int,
    private val storage: DeviceBuffer,
    val tlas: AccelerationStructure,
    private val instances: DeviceBuffer,
    val instancesAddress: Long,
    val geometryTable: DeviceBuffer,
    val geometryTableAddress: Long,
    private val scratch: DeviceBuffer,
    val scratchAddress: Long,
) : AutoCloseable {
    var published: PublishedKey? = null
    var count = 0
    var terrainCount = 0
    var sceneRevision = 0L
    var featureCount = 0
    var hasProxies = false
    private var lastUse: CompletionToken? = null

    fun markUsed(token: CompletionToken) {
        if (lastUse?.let { it < token } != false) lastUse = token
    }

    fun isBusy(completed: CompletionToken): Boolean = lastUse?.let { it > completed } == true

    override fun close() {
        tlas.close(); storage.close(); instances.close(); geometryTable.close(); scratch.close()
    }
}

internal class TlasRing(private val resources: AccelResources) : AutoCloseable {
    private val slots = ArrayList<TlasSlot>()

    fun acquire(capacity: Int, geomCapacity: Int, committed: TlasSlot?): TlasSlot {
        val completed = resources.context.completedToken()
        var index = -1
        for (i in slots.indices) {
            val candidate = slots[i]
            if (candidate === committed || candidate.isBusy(completed)) continue
            if (candidate.capacity >= capacity && candidate.geomCapacity >= geomCapacity) return candidate
            if (index < 0) index = i
        }
        val prev = if (index >= 0) slots[index] else null
        val slot = create(maxOf(capacity, prev?.capacity ?: 0), maxOf(geomCapacity, prev?.geomCapacity ?: 0))
        if (index >= 0) slots.set(index, slot).close() else slots += slot
        return slot
    }

    private fun create(capacity: Int, geomCap: Int): TlasSlot {
        val device = resources.device
        check(geomCap <= TerrainLayout.INSTANCE_CUSTOM_INDEX_COUNT) { "Geometry table exceeds custom index range" }
        val sizes = tlasSizes(device, capacity, TLAS_BUILD_FLAGS)
        val scratchBytes = maxOf(sizes.buildScratch, sizes.updateScratch)
        return closingOnFailure { owned ->
            val storage = DeviceBuffer.createDeviceLocal(device, sizes.structure,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true).also(owned::add)
            val tlas = AccelerationStructure.create(device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .also(owned::add)
            val instances = DeviceBuffer.createDeviceLocal(device, capacity * TerrainLayout.INSTANCE_BYTES,
                AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true).also(owned::add)
            val table = DeviceBuffer.createDeviceLocal(device, geomCap.toLong() * TerrainLayout.GEOMETRY_RECORD_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true).also(owned::add)
            val scratch = DeviceBuffer.createDeviceLocal(device, scratchBytes + resources.scratchAlignment,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true).also(owned::add)
            TlasSlot(
                capacity, geomCap, storage, tlas, instances, instances.deviceAddress(device), table, table.deviceAddress(device),
                scratch, VulkanMemory.alignUp(scratch.deviceAddress(device), resources.scratchAlignment),
            )
        }
    }

    override fun close() {
        slots.forEach(TlasSlot::close)
        slots.clear()
    }
}

internal class SlotRows(private val resources: AccelResources) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var capacity = 0
    private var rewriteAll = true
    val isRewriteAll: Boolean get() = rewriteAll
    var address = 0L
        private set

    fun invalidate() { rewriteAll = true }

    inline fun forEachDirty(count: Int, changed: BitSet, visit: (index: Int) -> Unit) {
        forEachRun(count, changed) { first, end ->
            for (index in first until end) visit(index)
        }
    }

    fun hasWrites(count: Int, changed: BitSet): Boolean =
        count > 0 && (rewriteAll || changed.nextSetBit(0) in 0 until count)

    fun write(commandBuffer: VkCommandBuffer, count: Int, changed: BitSet,
              fill: (index: Int, rows: ByteBuffer, at: Int) -> Unit): Long {
        if (count > capacity) grow(commandBuffer, count)
        var rows = 0
        var runs = 0
        forEachRun(count, changed) { first, end -> rows += end - first; runs++ }
        if (rows > 0) {
            val staged = resources.arenas.staging.allocate(rows.toLong() * ROW_BYTES, Long.SIZE_BYTES.toLong())
            val mapped = staged.mapped()
            resources.buildStackOfAtLeast(runs * VkBufferCopy.SIZEOF + VkBufferCopy.ALIGNOF).push().use { stack ->
                val copies = VkBufferCopy.malloc(runs, stack)
                var row = 0
                var run = 0
                forEachRun(count, changed) { first, end ->
                    copies[run++].srcOffset(staged.offset + row.toLong() * ROW_BYTES)
                        .dstOffset(first.toLong() * ROW_BYTES).size((end - first).toLong() * ROW_BYTES)
                    for (index in first until end) fill(index, mapped, row++ * ROW_BYTES)
                }
                VK10.vkCmdCopyBuffer(commandBuffer, staged.buffer.handle(), requireNotNull(buffer).handle(), copies)
            }
        }
        rewriteAll = false
        return rows.toLong() * ROW_BYTES
    }

    @PublishedApi
    internal inline fun forEachRun(count: Int, changed: BitSet, visit: (first: Int, end: Int) -> Unit) {
        if (count == 0) return
        if (rewriteAll) { visit(0, count); return }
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
        buffer?.close(); buffer = null; capacity = 0
    }
}

internal class TlasWriter(private val resources: AccelResources) : AutoCloseable {
    private val terrainRows = SlotRows(resources)
    private val featureRows = SlotRows(resources)
    private var terrainGeomOffsets = IntArray(0)
    private var featureGeomOffsets = IntArray(0)
    private var terrainGeomTotal = 0
    private var featureGeomTotal = 0
    private val terrainProxies = BitSet()
    private val instancePass =
        ComputePipeline.withPushConstants(resources.context, INSTANCE_PASS_SHADER, INSTANCE_PASS_PUSH_BYTES)

    fun invalidate() {
        terrainRows.invalidate()
        featureRows.invalidate()
        terrainGeomOffsets.fill(0)
        featureGeomOffsets.fill(0)
        terrainGeomTotal = 0
        featureGeomTotal = 0
        terrainProxies.clear()
    }

    fun invalidateFeatures() = featureRows.invalidate()

    fun prepareGeometries(sections: TerrainSections, features: FeatureBlases?): Int {
        val terrainCount = sections.instanceCount
        if (terrainGeomOffsets.size < terrainCount) terrainGeomOffsets = IntArray(maxOf(terrainCount, terrainGeomOffsets.size * 2))
        var tOffset = 0
        for (i in 0..<terrainCount) {
            if (terrainGeomOffsets[i] != tOffset) {
                terrainGeomOffsets[i] = tOffset
                sections.changed.set(i)
            }
            tOffset += sections.slot(i)?.blas?.geometries?.size ?: 0
        }
        terrainGeomTotal = tOffset

        val featureCount = features?.count ?: 0
        if (featureGeomOffsets.size < featureCount) featureGeomOffsets = IntArray(maxOf(featureCount, featureGeomOffsets.size * 2))
        var fOffset = 0
        if (features != null && featureCount > 0) {
            for (i in 0..<featureCount) {
                if (featureGeomOffsets[i] != fOffset) {
                    featureGeomOffsets[i] = fOffset
                    features.changed.set(i)
                }
                val count = when (i) {
                    FeatureBlases.DYNAMIC_SLOT -> features.dynamicSlot?.geometries?.size ?: 0
                    FeatureBlases.VIEWER_SLOT -> features.viewerSlot?.geometries?.size ?: 0
                    else -> features.blasAt(i).geometries.size
                }
                fOffset += count
            }
        }
        featureGeomTotal = fOffset
        return terrainGeomTotal + featureGeomTotal
    }

    fun write(
        commandBuffer: VkCommandBuffer, sections: TerrainSections, features: FeatureBlases?, anchor: StationaryWorldAnchor,
        proxyAddress: Long, slot: TlasSlot, worldFeaturesVisible: Boolean,
        selfMode: SelfMode,
        updateSourceTlas: Long,
    ) {
        val terrainCount = sections.instanceCount
        val featureCount = features?.count ?: 0
        val count = terrainCount + featureCount
        val writesRows = terrainRows.hasWrites(terrainCount, sections.changed) ||
            (features != null && featureRows.hasWrites(featureCount, features.changed))
        FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_ACCEL_METADATA).use {
            if (writesRows) commandBuffer.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            )
            var bytes = terrainRows.write(commandBuffer, terrainCount, sections.changed) { index, rows, at ->
                val section = requireNotNull(sections.slot(index))
                val blas = section.blas
                terrainProxies.set(index, section.state != SectionState.EMPTY && blas == null)
                val mask = when {
                    section.state == SectionState.EMPTY -> 0
                    blas == null -> TerrainLayout.PROXY_MASK
                    else -> TerrainLayout.TERRAIN_MASK
                }
                rows.putRow(
                    at,
                    SectionPos.sectionToBlockCoord(SectionPos.x(section.key)),
                    SectionPos.sectionToBlockCoord(SectionPos.y(section.key)),
                    SectionPos.sectionToBlockCoord(SectionPos.z(section.key)),
                    (mask shl CUSTOM_INDEX_BITS) or terrainGeomOffsets[index],
                    blas?.address ?: proxyAddress,
                    blas?.geometries.orEmpty(),
                    blas?.recordsAddress ?: 0L,
                    section.lightBase,
                )
            }
            if (features != null && featureCount > 0) {
                val featureMask = if (worldFeaturesVisible) TerrainLayout.TERRAIN_MASK else 0
                val anchorX = SectionPos.sectionToBlockCoord(anchor.sectionX)
                val anchorY = SectionPos.sectionToBlockCoord(anchor.sectionY)
                val anchorZ = SectionPos.sectionToBlockCoord(anchor.sectionZ)
                bytes += featureRows.write(commandBuffer, featureCount, features.changed) { index, rows, at ->
                    when (index) {
                        FeatureBlases.DYNAMIC_SLOT -> {
                            val dynamic = features.dynamicSlot
                            val mask = if (dynamic != null && worldFeaturesVisible) TerrainLayout.TERRAIN_MASK else 0
                            rows.putRow(
                                at, anchorX, anchorY, anchorZ,
                                TerrainLayout.FEATURE_CUSTOM_INDEX_FLAG or (mask shl CUSTOM_INDEX_BITS) or featureGeomOffsets[index],
                                dynamic?.address ?: proxyAddress, dynamic?.geometries.orEmpty(), dynamic?.recordsAddress ?: 0L, 0,
                            )
                        }
                        FeatureBlases.VIEWER_SLOT -> {
                            val viewer = features.viewerSlot
                            val mask = when {
                                viewer == null -> 0
                                selfMode == SelfMode.FULL -> TerrainLayout.TERRAIN_MASK
                                selfMode == SelfMode.LIGHTING_ONLY -> TerrainLayout.VIEWER_MASK
                                else -> 0
                            }
                            rows.putRow(
                                at, anchorX, anchorY, anchorZ,
                                TerrainLayout.FEATURE_CUSTOM_INDEX_FLAG or (mask shl CUSTOM_INDEX_BITS) or featureGeomOffsets[index],
                                viewer?.address ?: proxyAddress, viewer?.geometries.orEmpty(), viewer?.recordsAddress ?: 0L, 0,
                            )
                        }
                        else -> {
                            val blas = features.blasAt(index)
                            val key = features.sectionKeyAt(index)
                            rows.putRow(
                                at,
                                SectionPos.sectionToBlockCoord(SectionPos.x(key)),
                                SectionPos.sectionToBlockCoord(SectionPos.y(key)),
                                SectionPos.sectionToBlockCoord(SectionPos.z(key)),
                                TerrainLayout.FEATURE_CUSTOM_INDEX_FLAG or (featureMask shl CUSTOM_INDEX_BITS) or featureGeomOffsets[index],
                                blas.address, blas.geometries, blas.recordsAddress, features.lightBaseAt(index),
                            )
                        }
                    }
                }
            }
            if (writesRows) {
                commandBuffer.memoryBarrier(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT)
            }
            if (count > 0) expandRows(commandBuffer, anchor, slot, terrainCount, featureCount)
            commandBuffer.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or resources.context.shaderStages,
                VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR or VK10.VK_ACCESS_SHADER_READ_BIT,
            )
            resources.frame.tlasMetadataBytes += bytes
        }
        FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_ACCEL_TLAS).use {
            commandBuffer.buildTlas(
                slot.tlas.handle(), slot.instancesAddress, count, slot.scratchAddress, TLAS_BUILD_FLAGS, updateSourceTlas,
            )
            commandBuffer.barrierAfterAccelerationStructureBuild()
        }
        slot.count = count
        slot.terrainCount = terrainCount
        slot.featureCount = featureCount
        val firstProxy = terrainProxies.nextSetBit(0)
        slot.hasProxies = firstProxy in 0 until terrainCount
    }

    private fun expandRows(
        commandBuffer: VkCommandBuffer, anchor: StationaryWorldAnchor, slot: TlasSlot,
        terrainCount: Int, featureCount: Int,
    ) = MemoryStack.stackPush().use { stack ->
        val push = stack.malloc(INSTANCE_PASS_PUSH_BYTES)
            .putLong(terrainRows.address)
            .putLong(featureRows.address)
            .putLong(slot.instancesAddress)
            .putLong(slot.geometryTableAddress)
            .putInt(SectionPos.sectionToBlockCoord(anchor.sectionX))
            .putInt(SectionPos.sectionToBlockCoord(anchor.sectionY))
            .putInt(SectionPos.sectionToBlockCoord(anchor.sectionZ))
            .putInt(terrainCount)
            .putInt(featureCount)
            .putInt(terrainGeomTotal)
            .flip()
        instancePass.bind(commandBuffer)
        commandBuffer.pushComputeConstants(instancePass.layout, push)
        VK10.vkCmdDispatch(commandBuffer, Mth.positiveCeilDiv(terrainCount + featureCount, INSTANCE_PASS_GROUP), 1, 1)
    }

    override fun close() {
        instancePass.close()
        terrainRows.close()
        featureRows.close()
    }
}

private fun ByteBuffer.putRow(
    at: Int, blockX: Int, blockY: Int, blockZ: Int, word: Int,
    blasAddress: Long, geometries: List<BlasGeometry>, recordsAddress: Long, lightBase: Int,
) {
    putInt(at, blockX)
    putInt(at + Int.SIZE_BYTES, blockY)
    putInt(at + 2 * Int.SIZE_BYTES, blockZ)
    putInt(at + ROW_WORD, word)
    putLong(at + ROW_BLAS, blasAddress)
    putInt(at + ROW_GEOM_COUNT, geometries.size)
    putInt(at + ROW_GEOM_COUNT + Int.SIZE_BYTES, 0)
    putGeometries(at + ROW_GEOMETRIES, geometries, recordsAddress, lightBase)
}

private fun ByteBuffer.putGeometries(at: Int, geometries: List<BlasGeometry>, baseAddress: Long, lightBase: Int) {
    check(geometries.size <= MAX_GEOMETRIES_PER_SLOT)
    var recordsAddress = baseAddress
    for (index in geometries.indices) {
        val g = geometries[index]
        check(g.quadCount <= TerrainLayout.GEOMETRY_QUAD_COUNT_MASK) { "Quad count ${g.quadCount} overflows 31-bit field" }
        val record = at + index * TerrainLayout.GEOMETRY_RECORD_BYTES.toInt()
        putLong(record + TerrainLayout.GEOMETRY_TRIANGLES_OFFSET.toInt(), recordsAddress)
        putInt(record + TerrainLayout.GEOMETRY_LIGHT_BASE_OFFSET.toInt(), lightBase)
        val quadCountAndFlags = g.quadCount or if (g.indexed) TerrainLayout.GEOMETRY_INDEXED_TEXTURE_BIT else 0
        putInt(record + TerrainLayout.GEOMETRY_QUAD_COUNT_FLAGS_OFFSET.toInt(), quadCountAndFlags)
        recordsAddress += g.recordBytes
    }
}

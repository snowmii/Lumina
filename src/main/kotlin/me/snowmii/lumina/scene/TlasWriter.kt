package me.snowmii.lumina.scene

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.BoxBlas
import me.snowmii.lumina.vk.accel.buildTlas
import me.snowmii.lumina.vk.accel.tlasSizes
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterComputeWrites
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.UploadArenas
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.pipeline.AsyncGpuReadback
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

internal object SlotRowWriter {
    fun write(
        out: ByteBuffer, blockX: Int, blockY: Int, blockZ: Int,
        customIndexAndMask: Int, blasAddr: Long,
        g0Addr: Long, g0Light: Int, g0QuadFlags: Int,
        g1Addr: Long = 0L, g1Light: Int = 0, g1QuadFlags: Int = 0,
        geomCount: Int,
    ) {
        out.putInt(blockX).putInt(blockY).putInt(blockZ).putInt(customIndexAndMask)
        out.putLong(blasAddr).putInt(geomCount).putInt(0)
        out.putLong(g0Addr).putInt(g0Light).putInt(g0QuadFlags)
        out.putLong(g1Addr).putInt(g1Light).putInt(g1QuadFlags)
    }

    fun writeStaticBlas(out: ByteBuffer, blockX: Int, blockY: Int, blockZ: Int, mask: Int, geomBase: Int, blas: StaticBlas) {
        val indexed = if (blas.feature) TerrainLayout.GEOM_INDEXED_TEXTURE_BIT else 0
        val g0 = if (blas.hasSolid) blas.opaqueQuadCount else blas.nonOpaqueQuadCount
        val g0Addr = blas.recordsAddress
        val g1Addr = if (blas.hasSolid && blas.hasNonOpaque) {
            blas.recordsAddress + (blas.opaqueTriCount - blas.opaqueQuadCount).toLong() * TriangleRecord.BYTES
        } else 0L
        val g1 = if (blas.hasSolid && blas.hasNonOpaque) blas.nonOpaqueQuadCount else 0
        write(
            out, blockX, blockY, blockZ,
            (geomBase and TerrainLayout.CUSTOM_INDEX_GEOM_MASK) or ((mask and 0xFF) shl 24) or
                if (blas.feature) TerrainLayout.CUSTOM_INDEX_FEATURE_FLAG else 0,
            blas.built.deviceAddress, g0Addr, blas.lightBase, g0 or indexed, g1Addr, blas.lightBase, g1 or indexed, blas.geomCount,
        )
    }

    fun writeDynamicBlas(out: ByteBuffer, geomBase: Int, handle: DynamicBlasHandle) {
        val item = handle.item
        val g0 = item.geometries[0]
        val indexed = if (g0.indexed) TerrainLayout.GEOM_INDEXED_TEXTURE_BIT else 0
        val hasSecond = item.geometries.size > 1
        val g1Addr = if (hasSecond) {
            item.recordsAddress + (g0.triangleCount - g0.quadCount).toLong() * TriangleRecord.BYTES
        } else 0L
        write(
            out, item.blockX, item.blockY, item.blockZ,
            (geomBase and TerrainLayout.CUSTOM_INDEX_GEOM_MASK) or ((item.mask and 0xFF) shl 24) or
                if (g0.indexed) TerrainLayout.CUSTOM_INDEX_FEATURE_FLAG else 0,
            handle.structure.deviceAddress(),
            item.recordsAddress, item.lightBase, g0.quadCount or indexed,
            g1Addr, item.lightBase, if (hasSecond) item.geometries[1].quadCount or indexed else 0,
            item.geometries.size,
        )
    }
}

internal data class TlasLayout(
    val terrainTopology: Long,
    val terrainSlots: Int,
    val anchorX: Int,
    val anchorY: Int,
    val anchorZ: Int,
    val stillRevision: Long,
    val stillFeatures: Int,
    val movingFeatures: Int,
)

internal class TlasRing(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    private val pipeline = ComputePipeline.withPushConstants(context, "assets/lumina/shaders/tlas_instances.spv", PUSH_BYTES)
    private val slots = Array<Slot?>(RING_SIZE) { null }
    private var cursor = 0
    private var active: Slot? = null

    val tlasHandle: Long get() = active?.tlas?.handle() ?: VK10.VK_NULL_HANDLE
    val geometryTableHandle: Long get() = active?.geometry?.handle() ?: VK10.VK_NULL_HANDLE

    private class Slot(
        val tlasBuf: DeviceBuffer, val tlas: AccelerationStructure,
        val instances: DeviceBuffer, val geometry: DeviceBuffer,
        val tlasCapacity: Int, val geomCapacity: Int,
        var token: CompletionToken? = null, var layout: TlasLayout? = null,
    ) : AutoCloseable {
        override fun close() {
            tlas.close(); tlasBuf.close(); instances.close(); geometry.close()
        }
    }

    fun build(
        cmd: VkCommandBuffer, arenas: UploadArenas, layout: TlasLayout,
        terrainRowsAddr: Long, terrainCount: Int, terrainGeomCount: Int,
        featureRowsAddr: Long, featureCount: Int, featureGeomCount: Int,
    ): Boolean {
        val totalInstances = terrainCount + featureCount
        val totalGeoms = maxOf(1, terrainGeomCount + featureGeomCount)
        if (totalInstances == 0) {
            active = null; return false
        }
        val flags = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
            AS.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR
        val refitSource = active?.takeIf { holds(layout) }?.tlas?.handle() ?: VK10.VK_NULL_HANDLE
        val needSizes = tlasSizes(device, totalInstances, flags)
        var pickedIdx = -1
        for (attempt in 0..<RING_SIZE) {
            val candidate = (cursor + attempt) % RING_SIZE
            val s = slots[candidate]
            if (s == null || s.token == null || context.isComplete(s.token!!)) {
                pickedIdx = candidate
                break
            }
        }
        val slot = if (pickedIdx >= 0) {
            cursor = (pickedIdx + 1) % RING_SIZE
            val existing = slots[pickedIdx]
            if (existing != null && existing.tlasCapacity >= totalInstances && existing.geomCapacity >= totalGeoms && existing.tlasBuf.size() >= needSizes.structure) {
                existing
            } else {
                existing?.let { old -> old.token?.let { context.retire(it) { old.close() } } ?: old.close() }
                createSlot(totalInstances, totalGeoms, needSizes.structure, flags).also { slots[pickedIdx] = it }
            }
        } else {
            val evictIdx = cursor; cursor = (cursor + 1) % RING_SIZE
            slots[evictIdx]?.let { old -> old.token?.let { context.retire(it) { old.close() } } ?: old.close() }
            createSlot(totalInstances, totalGeoms, needSizes.structure, flags).also { slots[evictIdx] = it }
        }
        cmd.memoryBarrier(
            AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        MemoryStack.stackPush().use { stack ->
            val push = stack.malloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(terrainRowsAddr).putLong(featureRowsAddr)
                .putLong(slot.instances.deviceAddress(device)).putLong(slot.geometry.deviceAddress(device))
                .putInt(layout.anchorX).putInt(layout.anchorY).putInt(layout.anchorZ)
                .putInt(terrainCount).putInt(featureCount).putInt(terrainGeomCount).flip()
            pipeline.bind(cmd)
            cmd.pushComputeConstants(pipeline.layout, push)
        }
        VK10.vkCmdDispatch(cmd, (totalInstances + 63) / 64, 1, 1)
        cmd.barrierAfterComputeWrites()
        val scratchBytes = if (refitSource == VK10.VK_NULL_HANDLE) needSizes.buildScratch else needSizes.updateScratch
        val scratch = arenas.scratch.allocate(scratchBytes, context.scratchAlignment)
        cmd.buildTlas(slot.tlas.handle(), slot.instances.deviceAddress(device), totalInstances, scratch.address, flags, refitSource)
        slot.layout = layout
        cmd.barrierAfterAccelerationStructureBuild()
        active = slot
        return true
    }

    fun holds(layout: TlasLayout): Boolean = active?.layout == layout

    fun clearActive() {
        active = null
    }

    fun markSubmitted(token: CompletionToken) {
        active?.token = token
    }

    private fun createSlot(totalInstances: Int, totalGeoms: Int, needTlasBytes: Long, flags: Int): Slot {
        val instCap = VulkanMemory.nextPowerOfTwo(maxOf(totalInstances, MIN_INSTANCES).toLong()).toInt()
        val geomCap = VulkanMemory.nextPowerOfTwo(maxOf(totalGeoms, MIN_GEOMETRIES).toLong()).toInt()
        val tlasBytes = VulkanMemory.nextPowerOfTwo(maxOf(needTlasBytes, tlasSizes(device, instCap, flags).structure))
        val tlasBuf = DeviceBuffer.createDeviceLocal(
            device,
            tlasBytes,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
            true,
            context.sharedComputeQueueFamilies,
        )
        val tlas = AccelerationStructure.create(device, tlasBuf, AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, tlasBytes)
        val instances = DeviceBuffer.createDeviceLocal(
            device,
            instCap.toLong() * INSTANCE_BYTES,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
            true,
            context.sharedComputeQueueFamilies,
        )
        val geometry = DeviceBuffer.createDeviceLocal(
            device,
            geomCap.toLong() * TerrainLayout.GEOMETRY_INFO_BYTES,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
            true,
            context.sharedComputeQueueFamilies,
        )
        return Slot(tlasBuf, tlas, instances, geometry, instCap, geomCap)
    }

    override fun close() {
        slots.forEach { it?.close() }; slots.fill(null); active = null
        pipeline.close()
    }

    private companion object {
        const val RING_SIZE = 3
        const val INSTANCE_BYTES = 64L
        const val PUSH_BYTES = 56
        const val MIN_INSTANCES = 256
        const val MIN_GEOMETRIES = 512
    }
}

internal class ProxyAabbBlas(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    private val aabbBuf = DeviceBuffer.createDeviceLocal(
        device,
        24L,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
        true,
        context.sharedComputeQueueFamilies,
    )
    private val blasBuf: DeviceBuffer
    private val blas: AccelerationStructure
    val requestBuffer = DeviceBuffer.createDeviceLocal(
        device,
        REQUEST_BYTES,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        false,
        context.sharedComputeQueueFamilies,
    )
    private val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
    val deviceAddress: Long get() = blas.deviceAddress()

    init {
        val box = BoxBlas(aabbBuf.deviceAddress(device), 24L, AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
        val sizes = box.sizes(device)
        blasBuf = DeviceBuffer.createDeviceLocal(
            device,
            sizes.structure,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
            true,
            context.sharedComputeQueueFamilies,
        )
        blas =
            AccelerationStructure.create(device, blasBuf, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, sizes.structure)
        val staging = DeviceBuffer.createStaging(device, 24L)
        staging.mapped().order(ByteOrder.LITTLE_ENDIAN).putFloat(0f).putFloat(0f).putFloat(0f).putFloat(16f).putFloat(16f)
            .putFloat(16f)
        val scratch = DeviceBuffer.createDeviceLocal(
            device,
            sizes.buildScratch,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
            true,
            context.sharedComputeQueueFamilies,
        )
        val built = context.asyncCompute().submit { cmd ->
            cmd.copyBuffer(staging.handle(), aabbBuf.handle(), 24L)
            cmd.barrierAfterTransfer()
            box.build(cmd, blas.handle(), scratch.deviceAddress(device))
            cmd.barrierAfterAccelerationStructureBuild()
        }
        context.retire(built) { staging.close(); scratch.close() }
    }

    fun clearRequests(cmd: VkCommandBuffer) = VK10.vkCmdFillBuffer(cmd, requestBuffer.handle(), 0L, REQUEST_BYTES, 0)

    fun recordReadback(cmd: VkCommandBuffer) {
        if (!readback.beginRecord(REQUEST_BYTES)) return
        cmd.memoryBarrier(
            context.shaderStages,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        cmd.copyBuffer(requestBuffer.handle(), readback.handle, REQUEST_BYTES)
        readback.recordHostBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
    }

    fun markSubmitted(token: CompletionToken) = readback.onSubmitted(token)

    inline fun drainRequestedSlots(action: (Int) -> Unit) {
        val bits = BitSet.valueOf(readback.pollIfComplete() ?: return)
        var slot = bits.nextSetBit(0)
        while (slot >= 0) {
            action(slot)
            slot = bits.nextSetBit(slot + 1)
        }
    }

    override fun close() {
        readback.close(); requestBuffer.close(); blas.close(); blasBuf.close(); aabbBuf.close()
    }

    companion object {
        const val REQUEST_BYTES = TerrainLayout.MAX_PROXY_REQUESTS / Byte.SIZE_BITS.toLong()
    }
}

package me.snowmii.lumina.scene

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationSizes
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.CompactedSizeQueries
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.TriangleExtension
import me.snowmii.lumina.vk.accel.TriangleRange
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.triangleBlasSizes
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.FrameArena
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.UploadArenas
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import java.nio.ByteOrder
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

internal class BlasGeometry(
    override val triangleCount: Int,
    override val opaque: Boolean,
    val quadCount: Int,
    val indexed: Boolean,
) : TriangleRange

internal fun queryBlasSizing(
    device: VkDevice, geometries: List<TriangleRange>, flags: Int, extension: TriangleExtension? = null,
): AccelerationSizes = MemoryStack.stackPush().use { stack ->
    triangleBlasSizes(device, stack, geometries, TerrainLayout.POSITION_BYTES, flags, extension)
}

internal fun staticBlasFlags(): Int =
    AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or AS.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR

internal fun dynamicBlasFlags(): Int =
    AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR

internal class StaticBlas internal constructor(
    val handle: Long,
    val deviceAddress: Long,
    val recordsAddress: Long,
    val opaqueTriCount: Int,
    val opaqueQuadCount: Int,
    val nonOpaqueTriCount: Int,
    val nonOpaqueQuadCount: Int,
    val geomCount: Int,
    val hasSolid: Boolean,
    val hasNonOpaque: Boolean,
    val lightBase: Int,
    val feature: Boolean,
    internal val owned: List<AutoCloseable>,
) : AutoCloseable {
    override fun close() = owned.forEach(AutoCloseable::close)
}

internal class StaticBlasManager(private val context: VulkanContext) : AutoCloseable {
    private val device: VkDevice = context.vkDevice
    private val pool = GpuBufferPool(
        device,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
        256L,
        "lumina:blas_static",
        sharedQueueFamilies = context.sharedComputeQueueFamilies,
    )
    private val dataPool = GpuBufferPool(
        device,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
        32L,
        "lumina:blas_records",
        sharedQueueFamilies = context.sharedComputeQueueFamilies,
    )
    private val dynamicRing = DynamicBlasRing(context)
    private val pendingCompacts = ArrayList<PendingCompact>()
    private val retired = ArrayList<Pair<CompletionToken, AutoCloseable>>()

    private class PendingCompact(
        val blas: StaticBlas, val src: AccelerationStructure, val queries: CompactedSizeQueries,
        val token: CompletionToken,
    )

    fun buildBatchStatic(
        cmd: VkCommandBuffer, arenas: UploadArenas, items: List<Pair<MeshBucket, Int>>, feature: Boolean = false,
    ): List<StaticBlas> {
        if (items.isEmpty()) return emptyList()
        val out = ArrayList<StaticBlas>(items.size)
        val builds = ArrayList<TriangleBlasBuild>(items.size)
        for ((mesh, lightBase) in items) {
            if (mesh.triangleCount == 0) continue
            val geoms = ArrayList<BlasGeometry>(2)
            if (mesh.hasSolid) geoms += BlasGeometry(mesh.opaqueTriCount, true, mesh.opaqueQuadCount, false)
            if (mesh.hasNonOpaque) geoms += BlasGeometry(mesh.nonOpaqueTriCount, false, mesh.nonOpaqueQuadCount, false)
            val posBytes = mesh.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            val recBytes = mesh.recordCount.toLong() * TriangleRecord.BYTES
            val posStage = arenas.staging.allocate(posBytes, 16L)
            val recStage = arenas.staging.allocate(recBytes, 32L)
            mesh.writePositions(posStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            mesh.writeRecords(recStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            val dstRec = dataPool.allocate(recBytes, 32L)
            val dstPos = arenas.scratch.allocate(posBytes, 16L)
            cmd.copyBuffer(posStage.buffer.handle(), dstPos.buffer.handle(), posBytes, posStage.offset, dstPos.offset)
            cmd.copyBuffer(recStage.buffer.handle(), dstRec.buffer.handle(), recBytes, recStage.offset, 0L)
            val flags = dynamicBlasFlags()
            val sizes = queryBlasSizing(device, geoms, flags)
            val storage = pool.allocate(sizes.structure, 256L)
            val structure = AccelerationStructure.create(
                device,
                storage.buffer,
                AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
                sizes.structure,
            )
            val scratch = arenas.scratch.allocate(sizes.buildScratch, context.scratchAlignment)
            builds += TriangleBlasBuild(structure.handle(), geoms, dstPos.address, scratch.address, flags)
            out += StaticBlas(
                structure.handle(), structure.deviceAddress(), dstRec.deviceAddress(),
                mesh.opaqueTriCount, mesh.opaqueQuadCount, mesh.nonOpaqueTriCount, mesh.nonOpaqueQuadCount,
                geoms.size, mesh.hasSolid, mesh.hasNonOpaque, lightBase, feature, listOf(structure, storage, dstRec),
            )
        }
        cmd.barrierAfterTransfer()
        if (builds.isNotEmpty()) {
            cmd.buildTriangleBlases(builds, TerrainLayout.POSITION_BYTES) { MemoryStack.stackGet() }
            cmd.barrierAfterAccelerationStructureBuild()
        }
        return out
    }

    fun buildDynamicBatch(
        cmd: VkCommandBuffer, arenas: UploadArenas, items: List<DynamicBlasItem>,
    ): List<DynamicBlasHandle> = dynamicRing.build(cmd, arenas, items)

    fun retire(token: CompletionToken, resource: AutoCloseable) {
        retired += token to resource
    }

    fun reclaim(completed: CompletionToken) {
        dynamicRing.reclaim(completed)
        retired.removeAll { (t, r) ->
            if (t <= completed) {
                r.close(); true
            } else false
        }
        val iter = pendingCompacts.iterator()
        while (iter.hasNext()) {
            val p = iter.next()
            if (p.token <= completed) {
                p.queries.close(); p.src.close(); iter.remove()
            }
        }
    }

    fun seal(token: CompletionToken) = dynamicRing.seal(token)

    fun memorySummary(): String = "blas=${pool.memorySummary()} records=${dataPool.memorySummary()}"

    override fun close() {
        retired.forEach { it.second.close() }; retired.clear()
        pendingCompacts.forEach { it.queries.close(); it.src.close() }; pendingCompacts.clear()
        dynamicRing.close()
        dataPool.close(); pool.close()
    }
}

internal class DynamicBlasItem(
    val geometries: List<BlasGeometry>,
    val positionsAddress: Long,
    val recordsAddress: Long,
    val lightBase: Int,
    val mask: Int,
    val blockX: Int,
    val blockY: Int,
    val blockZ: Int,
)

internal class DynamicBlasHandle(
    val item: DynamicBlasItem,
    val structure: AccelerationStructure,
)

internal class DynamicBlasRing(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    private val flags = dynamicBlasFlags()
    private val arena = FrameArena(
        create = { size ->
            DeviceBuffer.createDeviceLocal(
                device, size,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
                deviceAddress = true, sharedQueueFamilies = context.sharedComputeQueueFamilies,
            )
        },
        base = { it.deviceAddress(device) },
    )
    private val openStructures = ArrayList<AccelerationStructure>()
    private val sealedStructures = ArrayDeque<Pair<CompletionToken, List<AccelerationStructure>>>()

    fun build(cmd: VkCommandBuffer, arenas: UploadArenas, items: List<DynamicBlasItem>): List<DynamicBlasHandle> {
        if (items.isEmpty()) return emptyList()
        val handles = ArrayList<DynamicBlasHandle>(items.size)
        val builds = ArrayList<TriangleBlasBuild>(items.size)
        for (item in items) {
            if (item.geometries.isEmpty()) continue
            val sizes = queryBlasSizing(device, item.geometries, flags)
            val storage = arena.allocate(sizes.structure, 256L)
            val scratch = arenas.scratch.allocate(sizes.buildScratch, context.scratchAlignment)
            val structure = AccelerationStructure.createOnHandle(
                device, storage.buffer.handle(), sizes.structure,
                AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, storage.offset,
            )
            openStructures += structure
            builds += TriangleBlasBuild(structure.handle(), item.geometries, item.positionsAddress, scratch.address, flags)
            handles += DynamicBlasHandle(item, structure)
        }
        if (builds.isNotEmpty()) {
            cmd.buildTriangleBlases(builds, TerrainLayout.POSITION_BYTES) { MemoryStack.stackGet() }
            cmd.barrierAfterAccelerationStructureBuild()
        }
        return handles
    }

    fun seal(token: CompletionToken) {
        if (openStructures.isNotEmpty()) {
            sealedStructures.addLast(token to ArrayList(openStructures))
            openStructures.clear()
        }
        arena.seal(token)
    }

    fun reclaim(completed: CompletionToken) {
        while (sealedStructures.firstOrNull()?.first?.let { it <= completed } == true) {
            sealedStructures.removeFirst().second.forEach(AccelerationStructure::close)
        }
        arena.reclaim(completed)
    }

    override fun close() {
        openStructures.forEach(AccelerationStructure::close); openStructures.clear()
        sealedStructures.forEach { it.second.forEach(AccelerationStructure::close) }; sealedStructures.clear()
        arena.close()
    }
}

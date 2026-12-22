package me.snowmii.lumina.scene

import me.snowmii.lumina.scene.terrain.OpacityIndices
import me.snowmii.lumina.scene.terrain.OpacityMicromapData
import me.snowmii.lumina.scene.terrain.SharedMicromap
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationSizes
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.CompactedSizeQueries
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.TriangleExtension
import me.snowmii.lumina.vk.accel.TriangleRange
import me.snowmii.lumina.vk.accel.buildOpacityMicromaps
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.compactAccelerationStructure
import me.snowmii.lumina.vk.accel.queryMicromapSizing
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

private const val STATIC_BLAS_FLAGS =
    AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or AS.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR

private const val DYNAMIC_BLAS_FLAGS = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR

/** What rays walk through, and the storage it lives in. */
internal class BuiltBlas(val handle: Long, val deviceAddress: Long, val bytes: Long, private val owned: List<AutoCloseable>) : AutoCloseable {
    override fun close() = owned.forEach(AutoCloseable::close)
}

internal class StaticBlas(
    var built: BuiltBlas,
    val recordsAddress: Long,
    val opaqueTriCount: Int,
    val opaqueQuadCount: Int,
    val nonOpaqueQuadCount: Int,
    val geomCount: Int,
    val hasSolid: Boolean,
    val hasNonOpaque: Boolean,
    val lightBase: Int,
    val feature: Boolean,
    private val owned: List<AutoCloseable>,
) : AutoCloseable {
    var retired = false

    override fun close() {
        built.close(); owned.forEach(AutoCloseable::close)
    }
}

internal class StaticBlasManager(private val context: VulkanContext) : AutoCloseable {
    private val device: VkDevice = context.vkDevice
    private val pool = blasPool("lumina:blas_built")
    private val compactedPool = blasPool("lumina:blas_compacted")
    private val dataPool = GpuBufferPool(
        device,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
        32L,
        "lumina:blas_records",
        sharedQueueFamilies = context.sharedComputeQueueFamilies,
    )
    private val dynamicRing = DynamicBlasRing(context)
    private val sizeQueries = CompactedSizeQueries(device)
    private val unsealedSizes = ArrayList<PendingSizes>()
    private val pendingSizes = ArrayDeque<Pair<CompletionToken, PendingSizes>>()
    private val replaced = ArrayList<AutoCloseable>()
    private val retired = ArrayList<Pair<CompletionToken, AutoCloseable>>()
    private var micromap: SharedMicromap? = null

    private fun blasPool(name: String) = GpuBufferPool(
        device,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
        256L,
        name,
        sharedQueueFamilies = context.sharedComputeQueueFamilies,
    )

    private class PendingSizes(val blases: List<StaticBlas>, val batch: CompactedSizeQueries.Batch)

    fun buildBatchStatic(
        cmd: VkCommandBuffer, arenas: UploadArenas, items: List<Pair<MeshBucket, Int>>, feature: Boolean = false,
    ): List<StaticBlas> {
        if (items.isEmpty()) return emptyList()
        val out = ArrayList<StaticBlas>(items.size)
        val builds = ArrayList<TriangleBlasBuild>(items.size)
        val micromaps = ArrayList<OpacityMicromap.Build>()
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
            val shared = mesh.opacity?.let { micromapFor(it, cmd, arenas, micromaps) }
            val extension = shared?.let { attachOpacity(mesh.opacity, it, geoms.lastIndex, cmd, arenas) }
            val sizes = queryBlasSizing(device, geoms, STATIC_BLAS_FLAGS, extension)
            val built = createBlas(pool, sizes.structure)
            val scratch = arenas.scratch.allocate(sizes.buildScratch, context.scratchAlignment)
            builds += TriangleBlasBuild(built.handle, geoms, dstPos.address, scratch.address, STATIC_BLAS_FLAGS, extension)
            out += StaticBlas(
                built, dstRec.deviceAddress(), mesh.opaqueTriCount, mesh.opaqueQuadCount, mesh.nonOpaqueQuadCount,
                geoms.size, mesh.hasSolid, mesh.hasNonOpaque, lightBase, feature, listOfNotNull(dstRec, shared?.retain()),
            )
        }
        cmd.barrierAfterTransfer()
        if (builds.isNotEmpty()) {
            cmd.buildOpacityMicromaps(micromaps)
            cmd.buildTriangleBlases(builds, TerrainLayout.POSITION_BYTES) { MemoryStack.stackGet() }
            cmd.barrierAfterAccelerationStructureBuild()
            unsealedSizes += PendingSizes(out, sizeQueries.record(cmd, LongArray(out.size) { out[it].built.handle }))
        }
        return out
    }

    private fun createBlas(pool: GpuBufferPool, bytes: Long): BuiltBlas {
        val storage = pool.allocate(bytes, 256L)
        val structure = AccelerationStructure.create(device, storage.buffer, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
        return BuiltBlas(structure.handle(), structure.deviceAddress(), bytes, listOf(structure, storage))
    }

    /** The shared pictures, uploaded again only when a mesh brings one they lack. */
    private fun micromapFor(
        opacity: OpacityIndices, cmd: VkCommandBuffer, arenas: UploadArenas, builds: MutableList<OpacityMicromap.Build>,
    ): SharedMicromap {
        micromap?.let { if (it.registry === opacity.registry && it.triangleCount > opacity.highest) return it }
        val pictures = opacity.registry.snapshot()
        val created = OpacityMicromap.create(device, pictures.levelUsage, context.sharedComputeQueueFamilies)
        val staging = arenas.staging.allocate(pictures.uploadBytes, OpacityMicromapData.ALIGNMENT)
        val input = arenas.scratch.allocate(pictures.uploadBytes, OpacityMicromapData.ALIGNMENT)
        pictures.write(staging.mapped().order(ByteOrder.LITTLE_ENDIAN))
        cmd.copyBuffer(staging.buffer.handle(), input.buffer.handle(), pictures.uploadBytes, staging.offset, input.offset)
        val scratchBytes = maxOf(1L, queryMicromapSizing(device, pictures.levelUsage).scratchBytes)
        val scratch = arenas.scratch.allocate(scratchBytes, context.scratchAlignment)
        builds += OpacityMicromap.Build(
            created.handle, input.address + pictures.dataOffset, input.address, scratch.address, pictures.levelUsage,
        )
        micromap?.release()
        return SharedMicromap(opacity.registry, pictures.triangleCount, created).also { micromap = it }
    }

    private fun attachOpacity(
        opacity: OpacityIndices, shared: SharedMicromap, cutoutGeometry: Int, cmd: VkCommandBuffer, arenas: UploadArenas,
    ): TriangleExtension {
        val bytes = opacity.values.size.toLong() * Int.SIZE_BYTES
        val staging = arenas.staging.allocate(bytes, Int.SIZE_BYTES.toLong())
        val indices = arenas.scratch.allocate(bytes, Int.SIZE_BYTES.toLong())
        staging.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(opacity.values)
        cmd.copyBuffer(staging.buffer.handle(), indices.buffer.handle(), bytes, staging.offset, indices.offset)
        return OpacityMicromapData.attach(opacity.levelUsage, indices.address, shared.handle, cutoutGeometry)
    }

    /** Copies finished builds into storage of the size they turned out to need. True if any address changed. */
    fun compact(cmd: VkCommandBuffer, completed: CompletionToken): Boolean {
        val before = replaced.size
        while (pendingSizes.firstOrNull()?.let { it.first <= completed } == true) {
            val finished = pendingSizes.removeFirst().second
            val sizes = sizeQueries.read(finished.batch)
            finished.blases.forEachIndexed { i, blas ->
                if (blas.retired || sizes[i] >= blas.built.bytes) return@forEachIndexed
                val copy = createBlas(compactedPool, sizes[i])
                cmd.compactAccelerationStructure(blas.built.handle, copy.handle)
                replaced += blas.built
                blas.built = copy
            }
        }
        if (replaced.size == before) return false
        cmd.barrierAfterAccelerationStructureBuild()
        return true
    }

    fun buildDynamicBatch(
        cmd: VkCommandBuffer, arenas: UploadArenas, items: List<DynamicBlasItem>,
    ): List<DynamicBlasHandle> = dynamicRing.build(cmd, arenas, items)

    fun retire(token: CompletionToken, blas: StaticBlas) {
        blas.retired = true
        retired += token to blas
    }

    fun reclaim(completed: CompletionToken) {
        dynamicRing.reclaim(completed)
        retired.removeAll { (t, r) ->
            if (t <= completed) {
                r.close(); true
            } else false
        }
    }

    fun seal(token: CompletionToken) {
        dynamicRing.seal(token)
        unsealedSizes.mapTo(pendingSizes) { token to it }; unsealedSizes.clear()
        replaced.mapTo(retired) { token to it }; replaced.clear()
    }

    override fun close() {
        retired.forEach { it.second.close() }; retired.clear()
        replaced.forEach(AutoCloseable::close); replaced.clear()
        micromap?.release()
        sizeQueries.close()
        dynamicRing.close()
        dataPool.close(); compactedPool.close(); pool.close()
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
            val sizes = queryBlasSizing(device, item.geometries, DYNAMIC_BLAS_FLAGS)
            val storage = arena.allocate(sizes.structure, 256L)
            val scratch = arenas.scratch.allocate(sizes.buildScratch, context.scratchAlignment)
            val structure = AccelerationStructure.createOnHandle(
                device, storage.buffer.handle(), sizes.structure,
                AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, storage.offset,
            )
            openStructures += structure
            builds += TriangleBlasBuild(structure.handle(), item.geometries, item.positionsAddress, scratch.address, DYNAMIC_BLAS_FLAGS)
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

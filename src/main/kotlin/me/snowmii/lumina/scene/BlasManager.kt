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
import me.snowmii.lumina.vk.debug.FrameInstrumentation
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
    var lightBase: Int,
    val feature: Boolean,
    private val owned: List<AutoCloseable>,
) : AutoCloseable {
    var ownerKey = 0L
    var retired = false

    override fun close() {
        built.close(); owned.forEach(AutoCloseable::close)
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

internal class CachedDynamicBlas(
    val handle: DynamicBlasHandle,
    private val recordsSlice: GpuBufferPool.Slice,
    private val storageSlice: GpuBufferPool.Slice,
) : AutoCloseable {
    override fun close() {
        handle.structure.close()
        storageSlice.close()
        recordsSlice.close()
    }
}

internal class DynamicBuildRequest(
    val item: DynamicBlasItem,
    val recordsSlice: GpuBufferPool.Slice,
)

internal class StaticBlasManager(private val context: VulkanContext) : AutoCloseable {
    private val device: VkDevice = context.vkDevice
    private val pool = blasPool("lumina:blas_built")
    private val compactedPool = blasPool("lumina:blas_compacted")
    private val dynamicPool = blasPool("lumina:blas_dynamic")
    private val dataPool = GpuBufferPool(
        device,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
        32L,
        "lumina:blas_records",
        sharedQueueFamilies = context.sharedComputeQueueFamilies,
    )
    private val sizeQueries = CompactedSizeQueries(device)
    private val pendingSizes = ArrayDeque<Pair<CompletionToken, PendingSizes>>()
    private val retired = ArrayList<Pair<CompletionToken, AutoCloseable>>()
    private var micromap: SharedMicromap? = null

    private fun blasPool(name: String) = GpuBufferPool(
        device,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
        256L,
        name,
        sharedQueueFamilies = context.sharedComputeQueueFamilies,
    )

    internal class PendingSizes(val blases: List<StaticBlas>, val batch: CompactedSizeQueries.Batch) {
        var sizes: LongArray? = null
        var cursor = 0
    }

    internal class PendingCompaction(val blas: StaticBlas, val copy: BuiltBlas)

    internal class BackgroundStaticResult(
        val terrainBlases: List<StaticBlas>,
        val stillBlases: List<StaticBlas>,
        val compactions: List<PendingCompaction>,
        val sizes: PendingSizes?,
    )

    fun allocateDynamicRecords(bytes: Long): GpuBufferPool.Slice = dataPool.allocate(bytes, 32L)

    fun hasPendingCompactions(completedAsync: CompletionToken): Boolean =
        pendingSizes.firstOrNull()?.let { it.first <= completedAsync } == true

    fun recordBackgroundStatic(
        cmd: VkCommandBuffer,
        arenas: UploadArenas,
        completedAsync: CompletionToken,
        terrainMeshes: List<MeshBucket>,
        stillMeshes: List<MeshBucket>,
        maxCompactions: Int,
    ): BackgroundStaticResult {
        val terrainOut = ArrayList<StaticBlas>(terrainMeshes.size)
        val stillOut = ArrayList<StaticBlas>(stillMeshes.size)
        val builds = ArrayList<TriangleBlasBuild>(terrainMeshes.size + stillMeshes.size)
        val micromaps = ArrayList<OpacityMicromap.Build>()

        fun stageMesh(mesh: MeshBucket, feature: Boolean, dest: MutableList<StaticBlas>) {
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
            dest += StaticBlas(
                built, dstRec.deviceAddress(), mesh.opaqueTriCount, mesh.opaqueQuadCount, mesh.nonOpaqueQuadCount,
                geoms.size, mesh.hasSolid, mesh.hasNonOpaque, 0, feature, listOfNotNull(dstRec, shared?.retain()),
            )
        }

        for (mesh in terrainMeshes) if (mesh.triangleCount > 0) stageMesh(mesh, false, terrainOut)
        for (mesh in stillMeshes) if (mesh.triangleCount > 0) stageMesh(mesh, true, stillOut)

        if (builds.isNotEmpty()) cmd.barrierAfterTransfer()
        if (micromaps.isNotEmpty()) cmd.buildOpacityMicromaps(micromaps)

        val compactions = ArrayList<PendingCompaction>()
        var budget = maxCompactions
        while (budget > 0 && pendingSizes.firstOrNull()?.let { it.first <= completedAsync } == true) {
            val finished = pendingSizes.first().second
            val sizes = finished.sizes ?: sizeQueries.read(finished.batch).also { finished.sizes = it }
            while (finished.cursor < finished.blases.size && budget > 0) {
                val i = finished.cursor++
                val blas = finished.blases[i]
                if (blas.retired || sizes[i] >= blas.built.bytes) continue
                val copy = createBlas(compactedPool, sizes[i])
                cmd.compactAccelerationStructure(blas.built.handle, copy.handle)
                compactions += PendingCompaction(blas, copy)
                budget--
            }
            if (finished.cursor >= finished.blases.size) pendingSizes.removeFirst()
        }

        var sizesBatch: PendingSizes? = null
        if (builds.isNotEmpty()) {
            FrameInstrumentation.gpu(cmd, "static-blas").use {
                cmd.buildTriangleBlases(builds, TerrainLayout.POSITION_BYTES) { MemoryStack.stackGet() }
                cmd.barrierAfterAccelerationStructureBuild()
            }
            val allBuilt = ArrayList<StaticBlas>(terrainOut.size + stillOut.size).apply {
                addAll(terrainOut); addAll(stillOut)
            }
            sizesBatch = PendingSizes(allBuilt, sizeQueries.record(cmd, LongArray(allBuilt.size) { allBuilt[it].built.handle }))
        } else if (compactions.isNotEmpty()) {
            cmd.barrierAfterAccelerationStructureBuild()
        }

        return BackgroundStaticResult(terrainOut, stillOut, compactions, sizesBatch)
    }

    fun sealBackground(bgToken: CompletionToken, sizes: PendingSizes?) {
        if (sizes != null) pendingSizes.addLast(bgToken to sizes)
    }

    fun discardBackground(result: BackgroundStaticResult) {
        result.terrainBlases.forEach { it.retired = true; it.close() }
        result.stillBlases.forEach { it.retired = true; it.close() }
        result.compactions.forEach { it.copy.close() }
    }

    fun buildDynamicBatch(
        cmd: VkCommandBuffer,
        arenas: UploadArenas,
        requests: List<DynamicBuildRequest>,
    ): List<CachedDynamicBlas> {
        if (requests.isEmpty()) return emptyList()
        val out = ArrayList<CachedDynamicBlas>(requests.size)
        val builds = ArrayList<TriangleBlasBuild>(requests.size)
        for (req in requests) {
            val item = req.item
            val sizes = queryBlasSizing(device, item.geometries, DYNAMIC_BLAS_FLAGS)
            val storageSlice = dynamicPool.allocate(sizes.structure, 256L)
            val structure = AccelerationStructure.create(
                device, storageSlice.buffer, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, sizes.structure,
            )
            val scratch = arenas.scratch.allocate(maxOf(1L, sizes.buildScratch), context.scratchAlignment)
            builds += TriangleBlasBuild(structure.handle(), item.geometries, item.positionsAddress, scratch.address, DYNAMIC_BLAS_FLAGS)
            out += CachedDynamicBlas(DynamicBlasHandle(item, structure), req.recordsSlice, storageSlice)
        }
        if (builds.isNotEmpty()) {
            cmd.buildTriangleBlases(builds, TerrainLayout.POSITION_BYTES) { MemoryStack.stackGet() }
            cmd.barrierAfterAccelerationStructureBuild()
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

    fun retire(token: CompletionToken, resource: AutoCloseable) {
        if (resource is StaticBlas) resource.retired = true
        retired += token to resource
    }

    fun reclaim(completed: CompletionToken) {
        retired.removeAll { (t, r) ->
            if (t <= completed) {
                r.close(); true
            } else false
        }
    }

    override fun close() {
        retired.forEach { it.second.close() }; retired.clear()
        pendingSizes.clear()
        micromap?.release()
        sizeQueries.close()
        dataPool.close(); dynamicPool.close(); compactedPool.close(); pool.close()
    }
}

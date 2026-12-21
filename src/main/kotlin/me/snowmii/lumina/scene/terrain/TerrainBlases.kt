package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.scene.AccelResources
import me.snowmii.lumina.scene.BlasGeometry
import me.snowmii.lumina.scene.BlasKind
import me.snowmii.lumina.scene.PooledBlas
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.closingOnFailure
import me.snowmii.lumina.scene.queryBlasSizing
import me.snowmii.lumina.scene.terrain.AtlasOpacityRegistry
import me.snowmii.lumina.scene.terrain.AtlasOpacitySnapshot
import me.snowmii.lumina.scene.terrain.OpacityMicromapData
import me.snowmii.lumina.scene.terrain.build
import me.snowmii.lumina.scene.terrain.opacityExtension
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.CompactedSizeQueries
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.buildOpacityMicromaps
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.compactAccelerationStructure
import me.snowmii.lumina.vk.accel.queryMicromapSizing
import me.snowmii.lumina.vk.commands.AsyncComputeQueue
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.FrameArena
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import org.lwjgl.vulkan.VkCommandBuffer
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class SharedOpacityMicromap(
    val registry: AtlasOpacityRegistry,
    val triangleCount: Int,
    private val micromap: OpacityMicromap,
) {
    val handle: Long get() = micromap.handle
    private val refs = AtomicInteger(1)

    fun build(snapshot: AtlasOpacitySnapshot, inputAddress: Long, scratchAddress: Long): OpacityMicromap.Build =
        micromap.build(snapshot, inputAddress, scratchAddress)

    fun retain(): SharedOpacityMicromap {
        check(refs.incrementAndGet() > 1) { "retaining closed shared opacity micromap" }
        return this
    }

    fun release() {
        if (refs.decrementAndGet() == 0) micromap.close()
    }
}

private class PendingSharedMicromap(
    val shared: SharedOpacityMicromap,
    val snapshot: AtlasOpacitySnapshot,
    val staging: DeviceBuffer,
    val scratchBytes: Long,
) {
    var referenced = false
}

private class ResolvedOpacity(
    val byRegistry: IdentityHashMap<AtlasOpacityRegistry, SharedOpacityMicromap>,
    val pending: List<PendingSharedMicromap>,
    val pendingByShared: IdentityHashMap<SharedOpacityMicromap, PendingSharedMicromap>,
) {
    companion object {
        val EMPTY = ResolvedOpacity(IdentityHashMap(), emptyList(), IdentityHashMap())
    }
}

private class ReadySection(val section: TerrainSections.Section, val packet: SectionBuildPacket)

private class PendingCompaction(
    val section: TerrainSections.Section,
    val blas: TerrainBlas,
    val compactedBytes: Long,
)

private class AtlasOpacityPool(private val resources: AccelResources) : AutoCloseable {
    private var active: SharedOpacityMicromap? = null
    private var builds = 0L

    fun resolve(nonEmpty: List<ReadySection>): ResolvedOpacity {
        val maxRequired = IdentityHashMap<AtlasOpacityRegistry, Int>()
        for (item in nonEmpty) {
            val opacity = item.packet.opacityLayout
            if (opacity.isEmpty) continue
            val registry = requireNotNull(opacity.registry)
            val prev = maxRequired[registry] ?: 0
            if (opacity.requiredTriangles > prev) maxRequired[registry] = opacity.requiredTriangles
        }
        if (maxRequired.isEmpty()) return ResolvedOpacity.EMPTY
        val byRegistry = IdentityHashMap<AtlasOpacityRegistry, SharedOpacityMicromap>(maxRequired.size)
        val pending = ArrayList<PendingSharedMicromap>(maxRequired.size)
        val pendingByShared = IdentityHashMap<SharedOpacityMicromap, PendingSharedMicromap>(maxRequired.size)
        try {
            for ((registry, needed) in maxRequired) {
                val existing = active
                if (existing != null && existing.registry === registry && existing.triangleCount >= needed) {
                    byRegistry[registry] = existing
                } else {
                    val snapshot = registry.snapshot()
                    val sizes = queryMicromapSizing(resources.device, snapshot.levelUsage)
                    val micromap = OpacityMicromap.create(
                        resources.device, snapshot.levelUsage, resources.context.sharedComputeQueueFamilies,
                    )
                    val staging = try {
                        DeviceBuffer.createStaging(resources.device, snapshot.uploadBytes).also { snapshot.write(it.mapped()) }
                    } catch (failure: Throwable) {
                        micromap.close()
                        throw failure
                    }
                    val shared = SharedOpacityMicromap(registry, snapshot.triangleCount, micromap)
                    val entry = PendingSharedMicromap(shared, snapshot, staging, sizes.scratchBytes)
                    byRegistry[registry] = shared
                    pending += entry
                    pendingByShared[shared] = entry
                }
            }
        } catch (failure: Throwable) {
            abort(pending)
            throw failure
        }
        return ResolvedOpacity(byRegistry, pending, pendingByShared)
    }

    fun commit(pending: List<PendingSharedMicromap>) {
        for (entry in pending) {
            if (entry.referenced) {
                active?.release()
                active = entry.shared
                builds++
            } else {
                entry.staging.close()
                entry.shared.release()
            }
        }
    }

    fun abort(pending: List<PendingSharedMicromap>) {
        for (entry in pending) {
            entry.staging.close()
            entry.shared.release()
        }
    }

    fun summary(): String = "atlas OMM builds $builds (${active?.triangleCount ?: 0} tris)"

    override fun close() {
        active?.release()
        active = null
    }
}

internal class TerrainBlas(
    acceleration: AccelerationStructure,
    storage: GpuBufferPool.Slice,
    records: GpuBufferPool.Slice,
    geometries: List<BlasGeometry>,
    private val micromap: SharedOpacityMicromap?,
    private val onClose: (PooledBlas) -> Unit,
) : PooledBlas(acceleration, storage, records, geometries, onClose) {
    private var ownsGeometry = true
    var compacting = false
    var pendingRetireToken: CompletionToken? = null

    fun moveInto(compacted: AccelerationStructure, compactedStorage: GpuBufferPool.Slice): TerrainBlas {
        check(ownsGeometry && !closed) { "terrain BLAS geometry already moved" }
        ownsGeometry = false
        return TerrainBlas(compacted, compactedStorage, records, geometries, micromap, onClose)
    }

    override fun releaseGeometry() {
        if (!ownsGeometry) return
        micromap?.release()
        records.close()
    }
}

internal class TerrainBuild(
    val section: TerrainSections.Section,
    val blas: TerrainBlas,
    val packet: SectionBuildPacket,
    val request: Long = section.request,
)

private class AsyncBuildBatch(
    val token: CompletionToken,
    val queries: CompactedSizeQueries.Batch,
    val builds: List<TerrainBuild>,
    val stagingToClose: List<DeviceBuffer>,
)

private class AsyncCompactionEntry(
    val section: TerrainSections.Section,
    val oldBlas: TerrainBlas,
    val compactedAcceleration: AccelerationStructure,
    val compactedStorage: GpuBufferPool.Slice,
)

private class AsyncCompactionBatch(
    val token: CompletionToken,
    val entries: List<AsyncCompactionEntry>,
)

internal class TerrainBlases(private val resources: AccelResources) : AutoCloseable {
    private val context = resources.context
    private val atlasOpacity = AtlasOpacityPool(resources)
    private val compactionQueries = CompactedSizeQueries(resources.device)
    private val asyncQueue: AsyncComputeQueue = context.asyncCompute()
    private val asyncBuilds = ArrayDeque<AsyncBuildBatch>()
    private val asyncCompactions = ArrayDeque<AsyncCompactionBatch>()
    private val pendingAsyncCompactions = ArrayList<PendingCompaction>()
    private var compactedBytesSaved = 0L
    private var firstBuilds = 0L
    private var rebuilds = 0L

    fun poll(
        sections: TerrainSections,
        onLanded: (Long) -> Unit = {},
    ): Boolean {
        val completed = asyncQueue.completedToken()
        var changed = false
        while (asyncBuilds.firstOrNull()?.let { it.token <= completed } == true) {
            val batch = asyncBuilds.removeFirst()
            for (staging in batch.stagingToClose) staging.close()
            val sizes = compactionQueries.read(batch.queries)
            for (index in batch.builds.indices) {
                val build = batch.builds[index]
                val section = build.section
                val blas = build.blas
                try {
                    if (sections.section(section.key) === section && section.request == build.request) {
                        if (section.blas == null) firstBuilds++ else rebuilds++
                        sections.land(section, blas, build.packet)
                        onLanded(section.key)
                        changed = true
                        val size = sizes[index]
                        if (size in 1L until blas.storageBytes) {
                            pendingAsyncCompactions += PendingCompaction(section, blas, size)
                        }
                    } else {
                        blas.close()
                    }
                } finally {
                    build.packet.close()
                }
            }
        }
        while (asyncCompactions.firstOrNull()?.let { it.token <= completed } == true) {
            val batch = asyncCompactions.removeFirst()
            for (entry in batch.entries) {
                val old = entry.oldBlas
                old.compacting = false
                if (sections.section(entry.section.key) === entry.section && entry.section.blas === old) {
                    val compacted = old.moveInto(entry.compactedAcceleration, entry.compactedStorage)
                    compactedBytesSaved += old.storageBytes - compacted.storageBytes
                    resources.blases += compacted
                    sections.replaceBlas(entry.section, compacted)
                    changed = true
                } else {
                    entry.compactedAcceleration.close()
                    entry.compactedStorage.close()
                    old.pendingRetireToken?.let { token ->
                        old.pendingRetireToken = null
                        context.retire(token, old::close)
                    }
                }
            }
        }
        return changed
    }

    fun submit(
        sections: TerrainSections,
        onLanded: (Long) -> Unit = {},
    ) {
        if (!sections.hasReady && pendingAsyncCompactions.isEmpty()) return
        val transient = resources.asyncArenas.transient
        val nonEmpty = landEmpty(sections, onLanded)
        val toCompact = if (pendingAsyncCompactions.isEmpty()) emptyList() else {
            ArrayList(pendingAsyncCompactions).also { pendingAsyncCompactions.clear() }
        }
        if (toCompact.isEmpty() && nonEmpty.isEmpty()) return
        var resolvedOpacity = ResolvedOpacity.EMPTY
        val entries = ArrayList<AsyncCompactionEntry>(toCompact.size)
        val builds = ArrayList<TerrainBuild>(nonEmpty.size)
        val inputs = ArrayList<TriangleBlasBuild>(nonEmpty.size)
        val micromaps = ArrayList<OpacityMicromap.Build>()
        val submittedStaging = ArrayList<DeviceBuffer>()
        var exhausted = false
        var queries: CompactedSizeQueries.Batch? = null
        val token = try {
            FrameInstrumentation.cpu(FrameInstrumentation.Zone.ACCEL_LAND).use {
                resolvedOpacity = atlasOpacity.resolve(nonEmpty)
                asyncQueue.submit { cb ->
                    for (item in toCompact) {
                        try {
                            val entry = closingOnFailure { owned ->
                                val created = resources.createBlas(resources.blasStorage, item.compactedBytes, owned)
                                cb.compactAccelerationStructure(item.blas.handle, created.acceleration.handle())
                                AsyncCompactionEntry(item.section, item.blas, created.acceleration, created.storage)
                            }
                            item.blas.compacting = true
                            entries += entry
                        } catch (failure: GpuMemoryExhaustedException) {
                            resources.reportPressure(failure)
                            break
                        }
                    }
                    for (item in nonEmpty) {
                        val section = item.section
                        val packet = item.packet
                        val request = section.request
                        sections.takeReady(section, packet)
                        try {
                            val blas = recordSectionBuild(cb, section, packet, resolvedOpacity, inputs)
                            builds += TerrainBuild(section, blas, packet, request)
                        } catch (failure: GpuMemoryExhaustedException) {
                            packet.close()
                            sections.demote(section)
                            resources.reportPressure(failure)
                            exhausted = true
                            break
                        }
                    }
                    if (builds.isNotEmpty()) {
                        recordPendingMicromaps(cb, transient, resolvedOpacity.pending, micromaps, submittedStaging)
                        cb.barrierAfterTransfer()
                        if (micromaps.isNotEmpty()) cb.buildOpacityMicromaps(micromaps)
                        cb.buildTriangleBlases(inputs, TerrainLayout.VERTEX_BYTES, resources::buildStackOfAtLeast)
                    }
                    if (entries.isNotEmpty() || builds.isNotEmpty()) {
                        cb.barrierAfterAccelerationStructureBuild()
                    }
                    if (builds.isNotEmpty()) {
                        queries = compactionQueries.record(cb, LongArray(builds.size) { builds[it].blas.handle })
                    }
                }
            }
        } catch (failure: Throwable) {
            for (entry in entries) {
                entry.oldBlas.compacting = false
                entry.compactedAcceleration.close()
                entry.compactedStorage.close()
            }
            for (build in builds) {
                build.blas.close()
                build.packet.close()
                sections.demote(build.section)
            }
            atlasOpacity.abort(resolvedOpacity.pending)
            throw failure
        }
        resources.asyncArenas.seal(token)
        atlasOpacity.commit(resolvedOpacity.pending)
        if (!exhausted) resources.relievePressure()
        if (entries.isNotEmpty()) asyncCompactions.addLast(AsyncCompactionBatch(token, entries))
        if (builds.isNotEmpty()) {
            resources.frame.terrainBlases += builds.size
            asyncBuilds.addLast(AsyncBuildBatch(token, requireNotNull(queries), builds, submittedStaging))
        }
    }

    private fun landEmpty(
        sections: TerrainSections,
        onLanded: (Long) -> Unit,
    ): List<ReadySection> {
        if (!sections.hasReady) return emptyList()
        val ready = sections.readySections()
        val nonEmpty = ArrayList<ReadySection>(ready.size)
        for (section in ready) {
            val packet = requireNotNull(section.ready)
            if (packet.empty) {
                sections.land(section, null, packet)
                onLanded(section.key)
                packet.close()
            } else {
                nonEmpty += ReadySection(section, packet)
            }
        }
        return nonEmpty
    }

    private fun recordSectionBuild(
        cb: VkCommandBuffer,
        section: TerrainSections.Section,
        packet: SectionBuildPacket,
        resolvedOpacity: ResolvedOpacity,
        inputs: MutableList<TriangleBlasBuild>,
    ): TerrainBlas {
        val arenas = resources.asyncArenas
        val transient = arenas.transient
        val mesh = packet.mesh
        val opacity = packet.opacity
        val shared = if (!packet.opacityLayout.isEmpty) {
            resolvedOpacity.byRegistry.getValue(requireNotNull(packet.opacityLayout.registry))
        } else null
        val sizing = if (shared != null) {
            queryBlasSizing(resources.device, packet.geometries, BlasKind.TERRAIN, packet.opacityLayout, shared.handle)
        } else {
            queryBlasSizing(resources.device, packet.geometries, BlasKind.TERRAIN)
        }
        val blas = closingOnFailure { owned ->
            val records = resources.records.allocate(packet.recordBytes, TriangleRecord.DEVICE_ALIGNMENT).also(owned::add)
            val created = resources.createBlas(resources.uncompactedStorage, sizing.storageBytes, owned)
            val scratch = transient.allocate(sizing.scratchBytes, resources.scratchAlignment).address
            val positions = transient.allocate(packet.vertexBytes, Float.SIZE_BYTES.toLong())
            arenas.upload(cb, records.handle, 0L, packet.recordBytes) { buf ->
                buf.asIntBuffer().put(mesh.records, 0, mesh.recordCount * TriangleRecord.UINTS)
            }
            arenas.upload(cb, positions.buffer.handle(), positions.offset, packet.vertexBytes) { buf ->
                buf.asFloatBuffer().put(mesh.vertices, 0, mesh.triangleCount * 9)
            }
            val ext = if (shared != null) {
                val retained = shared.retain().also { owned.add(AutoCloseable { it.release() }) }
                val indices = transient.allocate(packet.opacityLayout.indexBytes, OpacityMicromapData.ALIGNMENT)
                arenas.upload(cb, indices.buffer.handle(), indices.offset, packet.opacityLayout.indexBytes) { buf ->
                    opacity.writeIndices(buf)
                }
                opacityExtension(packet.opacityLayout, retained.handle, indices.address)
            } else null
            inputs += TriangleBlasBuild(created.acceleration.handle(), packet.geometries, positions.address, scratch, BlasKind.TERRAIN.flags, ext)
            TerrainBlas(created.acceleration, created.storage, records, packet.geometries, shared, resources.blases::remove)
        }
        shared?.let { resolvedOpacity.pendingByShared[it]?.referenced = true }
        resources.blases += blas
        return blas
    }

    private fun recordPendingMicromaps(
        cb: VkCommandBuffer,
        transient: FrameArena,
        pending: List<PendingSharedMicromap>,
        micromaps: MutableList<OpacityMicromap.Build>,
        submittedStaging: MutableList<DeviceBuffer>,
    ) {
        for (entry in pending) {
            if (!entry.referenced) continue
            val input = transient.allocate(entry.snapshot.uploadBytes, OpacityMicromapData.ALIGNMENT)
            val scratch = if (entry.scratchBytes > 0L) transient.allocate(entry.scratchBytes, resources.scratchAlignment).address else 0L
            cb.copyBuffer(entry.staging.handle(), input.buffer.handle(), entry.snapshot.uploadBytes, 0L, input.offset)
            resources.frame.stagedBytes += entry.snapshot.uploadBytes
            micromaps += entry.shared.build(entry.snapshot, input.address, scratch)
            submittedStaging += entry.staging
        }
    }

    fun summary(): String =
        "first builds $firstBuilds, rebuilds $rebuilds, compaction saved ${compactedBytesSaved shr 20} MiB, ${atlasOpacity.summary()}"

    override fun close() {
        asyncQueue.waitIdle()
        while (asyncBuilds.isNotEmpty()) {
            val batch = asyncBuilds.removeFirst()
            for (staging in batch.stagingToClose) staging.close()
            for (build in batch.builds) {
                build.blas.close()
                build.packet.close()
            }
        }
        while (asyncCompactions.isNotEmpty()) {
            val batch = asyncCompactions.removeFirst()
            for (entry in batch.entries) {
                entry.oldBlas.compacting = false
                entry.compactedAcceleration.close()
                entry.compactedStorage.close()
                if (entry.oldBlas.pendingRetireToken != null) {
                    entry.oldBlas.pendingRetireToken = null
                    entry.oldBlas.close()
                }
            }
        }
        atlasOpacity.close()
        pendingAsyncCompactions.clear()
        compactionQueries.close()
    }
}

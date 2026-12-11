package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.BlasBatch
import me.snowmii.lumina.engine.accel.BlasBuild
import me.snowmii.lumina.engine.accel.BlasKind
import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.PooledBlas
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.closingOnFailure
import me.snowmii.lumina.engine.gi.remapEmitterOrdinals
import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import me.snowmii.lumina.engine.material.opacity.opacityExtension
import me.snowmii.lumina.engine.material.opacity.stage
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.CompactedSizeQueries
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.compactAccelerationStructure
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import org.lwjgl.vulkan.VkCommandBuffer

internal class TerrainBlas(
    acceleration: AccelerationStructure,
    storage: GpuBufferPool.Slice,
    records: GpuBufferPool.Slice,
    geometries: List<BlasGeometry>,
    private val micromap: OpacityMicromap?,
    val glass: Boolean,
    private val onClose: (PooledBlas) -> Unit,
) : PooledBlas(acceleration, storage, records, geometries, onClose) {
    private var ownsGeometry = true

    /** A BLAS on [compacted] that takes over this one's records and micromap; this one keeps only its storage. */
    fun moveInto(compacted: AccelerationStructure, compactedStorage: GpuBufferPool.Slice): TerrainBlas {
        check(ownsGeometry && !closed) { "terrain BLAS geometry already moved" }
        ownsGeometry = false
        return TerrainBlas(compacted, compactedStorage, records, geometries, micromap, glass, onClose)
    }

    override fun releaseGeometry() {
        if (!ownsGeometry) return
        micromap?.close()
        records.close()
    }
}

internal class TerrainBuild(
    val section: TerrainSections.Section,
    val blas: TerrainBlas,
    val packet: SectionBuildPacket,
    val input: BlasBuild,
)

internal class PreparedTerrain(val builds: List<TerrainBuild>, val exhausted: Boolean)

private class CompactionBatch(
    val queries: CompactedSizeQueries.Batch,
    val builds: List<Pair<TerrainSections.Section, TerrainBlas>>,
) {
    lateinit var token: CompletionToken
}

/** Builds a BLAS for each meshed section, then copies it into smaller storage once the GPU reports its compacted size. */
internal class TerrainBlases(private val resources: AccelResources) : AutoCloseable {
    private val context = resources.context
    private val compactionQueries = CompactedSizeQueries(resources.device)
    private val compactions = ArrayDeque<CompactionBatch>()
    private var recordedCompaction: CompactionBatch? = null
    private var compactedBytesSaved = 0L
    private var firstBuilds = 0L
    private var rebuilds = 0L

    val compactionReady: Boolean
        get() = compactions.firstOrNull()?.token?.let(context::isComplete) == true

    /** Uploads the inputs of every section in [ready] into [batch]; stops at the first one that does not fit in memory. */
    fun prepare(
        commandBuffer: VkCommandBuffer, sections: TerrainSections,
        ready: List<Pair<TerrainSections.Section, SectionBuildPacket>>, batch: BlasBatch,
    ): PreparedTerrain {
        val builds = ArrayList<TerrainBuild>(ready.size)
        for ((section, packet) in ready) {
            if (packet.empty) {
                sections.land(section, null, packet)
                continue
            }
            try {
                val build = prepare(commandBuffer, sections, section, packet)
                builds += build
                batch += build.input
            } catch (failure: GpuMemoryExhaustedException) {
                sections.demote(section)
                resources.reportPressure(failure)
                return PreparedTerrain(builds, exhausted = true)
            }
        }
        return PreparedTerrain(builds, exhausted = false)
    }

    /** After the batch is recorded: queue the compacted-size queries and hand the new BLASes to [sections]. */
    fun land(commandBuffer: VkCommandBuffer, sections: TerrainSections, prepared: PreparedTerrain) {
        val builds = prepared.builds
        if (builds.isEmpty()) return
        resources.frame.terrainBlases += builds.size
        val handles = LongArray(builds.size) { builds[it].blas.handle }
        recordedCompaction = CompactionBatch(
            compactionQueries.record(commandBuffer, handles), builds.map { it.section to it.blas },
        )
        for (build in builds) {
            val section = build.section
            if (section.blas == null) firstBuilds++ else rebuilds++
            sections.land(section, build.blas, build.packet)
        }
    }

    fun markSubmitted(token: CompletionToken) {
        recordedCompaction?.let {
            it.token = token
            compactions.addLast(it)
        }
        recordedCompaction = null
    }

    fun compact(commandBuffer: VkCommandBuffer, sections: TerrainSections) {
        if (compactions.isEmpty()) return
        val completed = context.completedToken()
        var copied = false
        var exhausted = false
        while (compactions.firstOrNull()?.let { it.token <= completed } == true) {
            val batch = compactions.removeFirst()
            val sizes = compactionQueries.read(batch.queries)
            if (exhausted) continue
            for ((index, entry) in batch.builds.withIndex()) {
                val (section, blas) = entry
                val size = sizes[index]
                if (sections.section(section.key) !== section || section.blas !== blas || size <= 0L || size >= blas.storageBytes) continue
                val compacted = try {
                    copyCompacted(commandBuffer, blas, size)
                } catch (_: GpuMemoryExhaustedException) {
                    exhausted = true
                    break
                }
                compactedBytesSaved += blas.storageBytes - size
                resources.blases += compacted
                sections.replaceBlas(section, compacted)
                copied = true
            }
        }
        if (copied) commandBuffer.barrierAfterAccelerationStructureBuild()
    }

    fun summary(): String =
        "first builds $firstBuilds, rebuilds $rebuilds, compaction saved ${compactedBytesSaved shr 20} MiB"

    override fun close() {
        compactionQueries.close()
        compactions.clear()
        recordedCompaction = null
    }

    private fun prepare(
        commandBuffer: VkCommandBuffer,
        sections: TerrainSections,
        section: TerrainSections.Section,
        packet: SectionBuildPacket,
    ): TerrainBuild {
        val prepared = packet.prepared
        val attrs = packet.attrs
        val remappedOrdinals = sections.lightArena.planOrdinals(section.key, packet.lights)
        return closingOnFailure { owned ->
            val micromap = if (!BlasSizer.micromapsEnabled || packet.opacity.indices.isEmpty()) null
                else OpacityMicromap.create(resources.device, packet.opacity.triangles.size, OpacityMicromapData.LEVEL)
                    .also(owned::add)
            val sizing = if (micromap == null) packet.sizing
                else BlasSizer.querySizing(prepared.geometries, opacity = packet.opacity, micromapHandle = micromap.handle)
            val recordBytes = attrs.size * Int.SIZE_BYTES.toLong()
            val records = resources.records.allocate(maxOf(recordBytes, TriangleRecord.BYTES.toLong()),
                TriangleRecord.DEVICE_ALIGNMENT).also(owned::add)
            val created = resources.createBlas(resources.uncompactedStorage, sizing.storageBytes, owned)
            val scratch = resources.transient.allocate(sizing.scratchBytes, resources.scratchAlignment).address
            val positions = resources.transient.allocate(prepared.vertices.size * Float.SIZE_BYTES.toLong(), Float.SIZE_BYTES.toLong())
            val uploadAttrs = if (remappedOrdinals == null) attrs else attrs.copyOf().also {
                remapEmitterOrdinals(it, it.size / TriangleRecord.UINTS, remappedOrdinals)
            }
            resources.upload(commandBuffer, records.handle, 0L, recordBytes) { it.asIntBuffer().put(uploadAttrs) }
            resources.upload(commandBuffer, positions.buffer.handle(), positions.offset, positions.size) {
                it.asFloatBuffer().put(prepared.vertices)
            }
            val opacity = micromap?.stage(packet.opacity, scratch) { size, fill ->
                resources.uploadTransient(commandBuffer, size, OpacityMicromapData.ALIGNMENT, fill)
            }
            val blas = TerrainBlas(created.acceleration, created.storage, records, prepared.geometries, micromap,
                packet.glass, resources.blases::remove)
            resources.blases += blas
            val extension = opacity?.let { opacityExtension(packet.opacity, it.handle, it.indicesAddress) }
            val input = TriangleBlasBuild(
                blas.handle, blas.geometries, positions.address, scratch, BlasKind.TERRAIN.flags, extension,
            )
            TerrainBuild(section, blas, packet, BlasBuild(BlasKind.TERRAIN, input, opacity))
        }
    }

    private fun copyCompacted(commandBuffer: VkCommandBuffer, source: TerrainBlas, size: Long): TerrainBlas =
        closingOnFailure { owned ->
            val created = resources.createBlas(resources.blasStorage, size, owned)
            commandBuffer.compactAccelerationStructure(source.handle, created.acceleration.handle())
            source.moveInto(created.acceleration, created.storage)
        }
}

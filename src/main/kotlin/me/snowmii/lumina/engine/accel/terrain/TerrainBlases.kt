package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.BlasBatch
import me.snowmii.lumina.engine.accel.BlasBuild
import me.snowmii.lumina.engine.accel.PooledBlas
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.closingOnFailure
import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import me.snowmii.lumina.engine.material.opacity.opacityExtension
import me.snowmii.lumina.engine.material.opacity.build
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.CompactedSizeQueries
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.compactAccelerationStructure
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.copyBuffer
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

internal class StagedBlas(
    val acceleration: AccelerationStructure,
    val storage: GpuBufferPool.Slice,
    val records: GpuBufferPool.Slice,
    val micromap: OpacityMicromap?,
    val build: BlasBuild,
)

/**
 * The one landing step for a section packet, terrain or still block entities: creates the BLAS at the packet's size
 * and records the copies out of its staging; the BLAS and the packet's micromap are added to [owned].
 */
internal fun AccelResources.stageSectionBlas(
    commandBuffer: VkCommandBuffer, packet: SectionBuildPacket, storagePool: GpuBufferPool,
    owned: MutableList<AutoCloseable>,
): StagedBlas {
    val sizing = packet.sizing
    val kind = packet.kind
    val records = records.allocate(packet.recordBytes, TriangleRecord.DEVICE_ALIGNMENT).also(owned::add)
    val created = createBlas(storagePool, sizing.storageBytes, owned)
    val scratch = transient.allocate(sizing.scratchBytes, scratchAlignment).address
    val positions = transient.allocate(packet.vertexBytes, Float.SIZE_BYTES.toLong())
    val staging = packet.stagingHandle
    val micromap = packet.takeMicromap()?.also(owned::add)
    commandBuffer.copyBuffer(staging, records.handle, packet.recordBytes)
    commandBuffer.copyBuffer(staging, positions.buffer.handle(), packet.vertexBytes, packet.positionsOffset, positions.offset)
    val opacity = micromap?.let {
        val input = transient.allocate(packet.opacity.uploadBytes, OpacityMicromapData.ALIGNMENT)
        commandBuffer.copyBuffer(staging, input.buffer.handle(), packet.opacity.uploadBytes, packet.opacityOffset, input.offset)
        it.build(packet.opacity, input.address, scratch)
    }
    frame.stagedBytes += packet.stagedBytes
    val extension = opacity?.let { opacityExtension(packet.opacity, it.handle, it.indicesAddress) }
    val input = TriangleBlasBuild(
        created.acceleration.handle(), packet.geometries, positions.address, scratch, kind.flags, extension,
    )
    return StagedBlas(created.acceleration, created.storage, records, micromap, BlasBuild(kind, input, opacity))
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
                packet.close()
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
            resources.closeAfterCopy(build.packet)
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
        sections.lightArena.planOrdinals(section.key, packet.lights)?.let(packet::remapEmitters)
        return closingOnFailure { owned ->
            val staged = resources.stageSectionBlas(commandBuffer, packet, resources.uncompactedStorage, owned)
            val blas = TerrainBlas(staged.acceleration, staged.storage, staged.records, packet.geometries, staged.micromap,
                packet.glass, resources.blases::remove)
            resources.blases += blas
            TerrainBuild(section, blas, packet, staged.build)
        }
    }

    private fun copyCompacted(commandBuffer: VkCommandBuffer, source: TerrainBlas, size: Long): TerrainBlas =
        closingOnFailure { owned ->
            val created = resources.createBlas(resources.blasStorage, size, owned)
            commandBuffer.compactAccelerationStructure(source.handle, created.acceleration.handle())
            source.moveInto(created.acceleration, created.storage)
        }
}

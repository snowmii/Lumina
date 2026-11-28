package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.DirectFeatureMesh
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.capturesEntityGeometry
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.EmptyLevelChunk

/**
 * Captures every world feature into one stream per frame. The first-person viewer is captured separately so it
 * can keep its own visibility masks.
 */
internal class FeatureScene {
    private val blockColumns = Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockEntity>>()
    private var stream = DirectFeatureStream()
    private var nextStream = DirectFeatureStream()
    private var poses = GpuPoseStream()
    private var nextPoses = GpuPoseStream()
    private var viewerMesh: DirectFeatureMesh? = null
    private var viewerX = 0
    private var viewerY = 0
    private var viewerZ = 0
    private var level: ClientLevel? = null
    var worldRevision = 0L
        private set
    var viewerRevision = 0L
        private set
    var textureRevision = 0L
        private set
    val posedTriangles: Int get() = poses.triangleCount
    val isEmpty: Boolean get() = stream.triangleCount == 0 && poses.triangleCount == 0 && viewerMesh == null

    fun onLevelChange(newLevel: ClientLevel?) {
        invalidateMeshes()
        blockColumns.clear()
        level = newLevel
    }

    fun loadColumn(from: ClientLevel, x: Int, z: Int) {
        if (from !== level) return
        val chunk = from.chunkSource.getChunk(x, z, false) ?: return
        if (chunk is EmptyLevelChunk) return
        val column = ChunkPos.pack(x, z)
        val current = chunk.blockEntities
        if (current.isEmpty()) {
            blockColumns.remove(column)
            return
        }
        val tracked = Long2ObjectOpenHashMap<BlockEntity>(current.size)
        for ((pos, entity) in current) tracked.put(pos.asLong(), entity)
        blockColumns.put(column, tracked)
    }

    fun unloadColumn(from: ClientLevel, x: Int, z: Int) {
        if (from === level) blockColumns.remove(ChunkPos.pack(x, z))
    }

    fun dropUnloadedColumns(from: ClientLevel) {
        if (from !== level) return
        val columns = blockColumns.keys.iterator()
        while (columns.hasNext()) {
            val column = columns.nextLong()
            if (!from.chunkSource.hasChunk(ChunkPos.getX(column), ChunkPos.getZ(column))) columns.remove()
        }
    }

    fun registerBlockEntity(entity: BlockEntity) {
        val current = level ?: return
        if (entity.level !== current) return
        val pos = entity.blockPos
        val chunk = current.chunkSource.getChunk(sectionCoord(pos.x), sectionCoord(pos.z), false) ?: return
        if (chunk.blockEntities[pos] !== entity) return
        blockColumns.getOrPut(columnAt(pos)) { Long2ObjectOpenHashMap() }.put(pos.asLong(), entity)
    }

    fun removeBlockEntity(pos: BlockPos) {
        val column = columnAt(pos)
        val tracked = blockColumns[column] ?: return
        tracked.remove(pos.asLong())
        if (tracked.isEmpty()) blockColumns.remove(column)
    }

    fun invalidateMeshes() {
        dropViewer()
        if (stream.triangleCount != 0 || poses.triangleCount != 0) worldRevision++
        stream.clear()
        nextStream.clear()
        poses.clear()
        nextPoses.clear()
    }

    fun invalidateTextures(closedIndices: IntArray) {
        if (closedIndices.isEmpty()) return
        textureRevision++
        if (viewerMesh?.usesAnyTexture(closedIndices) == true) dropViewer()
        val removedStream = stream.discardTextures(closedIndices)
        if (poses.discardTextures(closedIndices) || removedStream) worldRevision++
    }

    fun update(capture: FeatureCapture?, origin: Long) {
        val current = level ?: return
        capture ?: return
        record(origin) { captured, capturedPoses ->
            if (blockColumns.isNotEmpty()) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
                for (column in blockColumns.values) for (entity in column.values) {
                    if (capture.shouldRender(entity)) capture.capture(entity, captured, capturedPoses)
                }
            }
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
                captureEntities(capture, current, captured, capturedPoses)
                capture.captureNameTags(captured)
            }
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.PARTICLE_CAPTURE).use {
                capture.captureParticles(captured)
            }
        }
        capture.retireClosedTextures()?.let(::invalidateTextures)
    }

    fun record(origin: Long, fill: (DirectFeatureStream, GpuPoseStream) -> Unit) {
        val captured = nextStream
        captured.begin(origin)
        val capturedPoses = nextPoses
        capturedPoses.clear()
        fill(captured, capturedPoses)
        if (!captured.hasSameGeometry(stream) || !capturedPoses.sameGeometry(poses)) worldRevision++
        nextStream = stream
        stream = captured
        nextPoses = poses
        poses = capturedPoses
    }

    private fun captureEntities(
        capture: FeatureCapture, level: ClientLevel, stream: DirectFeatureStream, poses: GpuPoseStream,
    ) {
        val viewerEntity = capture.viewerEntity
        var viewed = false
        capture.forEachEntity { state, entity ->
            if (!capturesEntityGeometry(state, capture.floatingTextMode)) return@forEachEntity
            if (entity.isRemoved || !isLoaded(level, entity)) return@forEachEntity
            val section = SectionPos.asLong(entity.blockPosition())
            if (entity === viewerEntity) {
                viewed = true
                updateViewer(section, capture.captureViewer(state, section))
            } else {
                capture.capture(state, section, stream, poses)
            }
        }
        if (!viewed) dropViewer()
    }

    fun updateViewer(section: Long, mesh: DirectFeatureMesh?) {
        if (mesh == null && viewerMesh == null) return
        viewerMesh = mesh
        viewerX = blockCoord(SectionPos.x(section))
        viewerY = blockCoord(SectionPos.y(section))
        viewerZ = blockCoord(SectionPos.z(section))
        viewerRevision++
    }

    private fun dropViewer() {
        if (viewerMesh != null) viewerRevision++
        viewerMesh = null
    }

    fun appendWorld(groups: FeatureGeometryGroups) {
        groups.addStream(stream)
        groups.includePoses(poses)
    }

    fun appendViewer(groups: FeatureGeometryGroups, head: Boolean) {
        groups.addMesh(viewerMesh, viewerX, viewerY, viewerZ, viewerHead = head)
    }

    private fun isLoaded(level: ClientLevel, entity: Entity): Boolean {
        val pos = entity.blockPosition()
        return level.chunkSource.hasChunk(sectionCoord(pos.x), sectionCoord(pos.z))
    }

    private fun columnAt(pos: BlockPos): Long = ChunkPos.pack(sectionCoord(pos.x), sectionCoord(pos.z))
    private fun sectionCoord(block: Int) = SectionPos.blockToSectionCoord(block)
    private fun blockCoord(section: Int) = SectionPos.sectionToBlockCoord(section)
}

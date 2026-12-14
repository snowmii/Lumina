package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.terrain.ALL_FACES_VISIBLE
import me.snowmii.lumina.engine.accel.terrain.SectionBuildPacket
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.gi.DynamicEmitters
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.setting.LuminaConfig
import net.minecraft.client.multiplayer.ClientChunkCache
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BeaconBeamOwner
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.EmptyLevelChunk

internal class FeatureScene {
    private var stream = DirectFeatureStream()
    private var dynamicScratch = DirectFeatureStream()
    private var poses = GpuPoseStream()
    private var posesScratch = GpuPoseStream()
    /** Ticking block entities by column, then by section; re-read from the chunk when its column is dirty. */
    private val tickingColumns = Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<ArrayList<BlockEntity>>>()
    private val dirtyColumns = LongOpenHashSet()
    private var seededColumns = false
    private val stillScratch = DirectFeatureStream()
    private val stillGroups = FeatureGeometryGroups()
    /** Texture indices of every captured still section, pinned while its BLAS reads them. */
    private val stillTextures = Long2ObjectOpenHashMap<IntArray>()
    private val dirtyStillSections = LongOpenHashSet()
    private val compositeWaits = HashMap<Any, LongOpenHashSet>()
    /** Still sections captured but not yet landed; an empty packet removes the section. */
    val stillPackets = Long2ObjectOpenHashMap<SectionBuildPacket>()
    var viewerBody = DirectFeatureStream()
        private set
    private var viewerScratch = DirectFeatureStream()
    val dynamicEmitters = DynamicEmitters()
    private var level: ClientLevel? = null
    var textureRevision = 0L
        private set
    var dynamicRevision = 0L
        private set
    var particleRevision = 0L
        private set
    var viewerRevision = 0L
        private set
    val posedTriangles: Int get() = poses.triangleCount
    val isEmpty: Boolean
        get() = stream.triangleCount == 0 && poses.triangleCount == 0 &&
            viewerBody.triangleCount == 0 && stillTextures.isEmpty() && stillPackets.isEmpty()

    fun onLevelChange(newLevel: ClientLevel?) {
        level = newLevel
        dynamicEmitters.clear()
        tickingColumns.clear()
        dirtyColumns.clear()
        seededColumns = false
        invalidateStaticSections()
    }

    fun onColumnLoad(cx: Int, cz: Int) {
        dirtyColumns.add(ChunkPos.pack(cx, cz))
    }

    fun onColumnUnload(cx: Int, cz: Int) {
        val column = ChunkPos.pack(cx, cz)
        dirtyColumns.remove(column)
        tickingColumns.remove(column)
        removeStaticSectionsForColumn(cx, cz)
    }

    fun onDropUnloadedColumns(current: ClientLevel) {
        val chunkSource = current.chunkSource
        fun dropped(column: Long): Boolean {
            val chunk = chunkSource.getChunk(ChunkPos.getX(column), ChunkPos.getZ(column), false)
            return chunk == null || chunk is EmptyLevelChunk
        }
        dirtyColumns.removeIf(::dropped)
        tickingColumns.keys.removeIf(::dropped)
        for (key in stillTextures.keys.toLongArray()) {
            if (dropped(ChunkPos.pack(SectionPos.x(key), SectionPos.z(key)))) removeStatic(key)
        }
    }

    fun onBlockChanged(pos: BlockPos) {
        dirtyColumns.add(ChunkPos.pack(pos))
        dirtyStillSections.add(SectionPos.asLong(pos))
    }

    private val pinnedStaticTextures = IntOpenHashSet()

    fun retireTextures(closedIndices: IntArray) {
        if (closedIndices.isEmpty()) return
        textureRevision++
        dynamicEmitters.textureRevision++
        val iter = stillTextures.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.any { it in closedIndices }) dirtyStillSections.add(entry.longKey)
        }
    }

    /** Drops every still section; each is captured again when its terrain section lands. */
    fun invalidateStaticSections() {
        dirtyStillSections.clear()
        compositeWaits.clear()
        stillPackets.values.forEach(SectionBuildPacket::close)
        stillPackets.clear()
        val keys = stillTextures.keys.iterator()
        while (keys.hasNext()) {
            val key = keys.nextLong()
            stillPackets.put(key, SectionBuildPacket.empty(key, ALL_FACES_VISIBLE))
        }
        stillTextures.clear()
    }

    fun update(
        capture: FeatureCapture, origin: Long, captureViewer: Boolean, worldFeaturesVisible: Boolean,
        sections: TerrainSections,
    ) {
        val current = level
        if (current == null) {
            clear(origin)
            return
        }
        dynamicScratch.begin(origin)
        posesScratch.clear()

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
            if (!seededColumns) {
                seededColumns = true
                sections.forEachReachableColumn { cx, cz -> dirtyColumns.add(ChunkPos.pack(cx, cz)) }
            }
            indexTickingColumns(current)
            captureStillSections(current, capture, sections)
        }

        val ox = dynamicScratch.originX
        val oy = dynamicScratch.originY
        val oz = dynamicScratch.originZ
        val stationary: DynamicEmitters.StationaryMark
        capture.beginWorld(dynamicScratch, posesScratch)
        try {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
                for (column in tickingColumns.values) {
                    val iterator = column.long2ObjectEntrySet().fastIterator()
                    while (iterator.hasNext()) {
                        val section = iterator.next()
                        if (!sections.isSectionReachable(section.longKey)) continue
                        for (entity in section.value) {
                            if (!capture.captureBlockEntity(entity, ox, oy, oz)) continue
                            dynamicScratch.owners.add(entity.blockPos.asLong())
                        }
                    }
                }
                val globals = current.globallyRenderedBlockEntities.iterator()
                while (globals.hasNext()) {
                    val entity = globals.next()
                    if (entity.isRemoved) {
                        globals.remove()
                    } else if (entity is BeaconBeamOwner && capture.captureBlockEntity(entity, ox, oy, oz)) {
                        dynamicScratch.owners.add(entity.blockPos.asLong())
                    }
                }
            }
            stationary = DynamicEmitters.StationaryMark.of(dynamicScratch, posesScratch)
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
                capture.forEachWorldEntity { state, entityId ->
                    capture.captureWorldEntity(state, ox, oy, oz)
                    dynamicScratch.owners.add(entityId.toLong())
                }
            }
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.PARTICLE_CAPTURE).use {
                capture.captureParticles(ox, oy, oz)
            }
        } finally {
            capture.endWorld()
        }

        captureViewerScratch(capture, origin, captureViewer, ox, oy, oz)

        if (LuminaConfig.neeAt) {
            dynamicEmitters.capture(
                worldStream = dynamicScratch.takeIf { worldFeaturesVisible },
                viewerStream = viewerScratch.takeIf { captureViewer },
                poses = posesScratch.takeIf { worldFeaturesVisible },
                stationary = stationary,
                origin = origin,
                textureSize = capture::textureSize,
            )
        }
        dynamicEmitters.finish()

        val dynamicChanged = ((stream.triangleCount > 0 || dynamicScratch.triangleCount > 0) &&
            !dynamicScratch.contentEquals(stream)) || !posesScratch.opaque.contentEquals(poses.opaque) ||
            !posesScratch.nonOpaque.contentEquals(poses.nonOpaque)
        val particlesChanged = !posesScratch.particles.contentEquals(poses.particles)
        if (dynamicChanged || particlesChanged) {
            val prevStream = stream
            stream = dynamicScratch
            dynamicScratch = prevStream
            val prevPoses = poses
            poses = posesScratch
            posesScratch = prevPoses
            if (dynamicChanged) dynamicRevision++
            if (particlesChanged) particleRevision++
        }

        val viewerChanged = (viewerBody.triangleCount > 0 || viewerScratch.triangleCount > 0) &&
            !viewerScratch.contentEquals(viewerBody)
        if (viewerChanged) {
            val prevViewer = viewerBody
            viewerBody = viewerScratch
            viewerScratch = prevViewer
            viewerRevision++
        }

        pinnedStaticTextures.clear()
        for (indices in stillTextures.values) pinnedStaticTextures.addAll(IntArrayList.wrap(indices))
        retireTextures(capture.retireUnusedComposites(pinnedStaticTextures))
    }

    private fun captureViewerScratch(capture: FeatureCapture, origin: Long, captureViewer: Boolean, ox: Int, oy: Int, oz: Int) {
        val state = if (captureViewer) capture.viewerRenderState else null
        viewerScratch.begin(origin)
        if (state == null) return
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
            capture.captureViewer(state, ox, oy, oz, viewerScratch)
        }
    }

    /** Captures the still block entities of every landed, edited or newly textured section into a packet. */
    private fun captureStillSections(current: ClientLevel, capture: FeatureCapture, sections: TerrainSections) {
        dirtyStillSections.removeIf { !sections.isMeshed(it) }
        dirtyStillSections.addAll(sections.landedSections)
        sections.landedSections.clear()
        val waits = compositeWaits.entries.iterator()
        while (waits.hasNext()) {
            val (key, waiting) = waits.next()
            if (!capture.isCompositeReady(key)) continue
            dirtyStillSections.addAll(waiting)
            waits.remove()
        }
        if (dirtyStillSections.isEmpty()) return
        val chunkSource = current.chunkSource
        val iter = dirtyStillSections.longIterator()
        while (iter.hasNext()) {
            val key = iter.nextLong()
            val entities = blockEntitiesOf(chunkSource, SectionPos.x(key), SectionPos.z(key))
            if (entities == null) {
                removeStatic(key)
                continue
            }
            captureStill(current, capture, key, entities)
            for (missed in capture.takeCompositeMisses()) compositeWaits.getOrPut(missed, ::LongOpenHashSet).add(key)
        }
        dirtyStillSections.clear()
    }

    private fun captureStill(current: ClientLevel, capture: FeatureCapture, key: Long, entities: Collection<BlockEntity>) {
        val sy = SectionPos.y(key)
        stillScratch.begin(key)
        capture.takeCompositeMisses()
        capture.beginWorld(stillScratch, poses = null)
        try {
            for (entity in entities) {
                if (entity is BeaconBeamOwner || SectionPos.blockToSectionCoord(entity.blockPos.y) != sy) continue
                if (!isStill(current, entity)) continue
                capture.captureBlockEntity(
                    entity, stillScratch.originX, stillScratch.originY, stillScratch.originZ, cullByDistance = false,
                )
            }
        } finally {
            capture.endWorld()
        }
        if (stillScratch.triangleCount == 0) {
            removeStatic(key)
            return
        }
        val lights = SectionLights.collect(stillScratch)
        val packet = try {
            stillGroups.addStream(stillScratch)
            checkNotNull(stillGroups.pack(key)).stageStill(key, lights)
        } finally {
            stillGroups.clear()
        }
        stillTextures.put(key, stillScratch.textureIndices.toIntArray())
        stillPackets.put(key, packet)?.close()
    }

    private fun indexTickingColumns(current: ClientLevel) {
        val iterator = dirtyColumns.longIterator()
        while (iterator.hasNext()) {
            val column = iterator.nextLong()
            val bySection = Long2ObjectOpenHashMap<ArrayList<BlockEntity>>()
            blockEntitiesOf(current.chunkSource, ChunkPos.getX(column), ChunkPos.getZ(column))?.forEach { entity ->
                if (entity is BeaconBeamOwner || isStill(current, entity)) return@forEach
                bySection.getOrPut(SectionPos.asLong(entity.blockPos), ::ArrayList) += entity
            }
            if (bySection.isEmpty()) tickingColumns.remove(column) else tickingColumns.put(column, bySection)
        }
        dirtyColumns.clear()
    }

    private fun removeStaticSectionsForColumn(cx: Int, cz: Int) {
        if (stillTextures.isEmpty()) return
        val keys = stillTextures.keys.toLongArray()
        for (key in keys) if (SectionPos.x(key) == cx && SectionPos.z(key) == cz) removeStatic(key)
    }

    private fun removeStatic(sectionKey: Long) {
        if (stillTextures.remove(sectionKey) == null) return
        stillPackets.put(sectionKey, SectionBuildPacket.empty(sectionKey, ALL_FACES_VISIBLE))?.close()
    }

    /** A still block entity has no ticker, so its geometry only changes when its block does. */
    private fun isStill(current: ClientLevel, entity: BlockEntity): Boolean =
        entity.blockState.getTicker(current, entity.type) == null

    /** The chunk's block entities, or null when the chunk is unloaded or has none. */
    private fun blockEntitiesOf(chunkSource: ClientChunkCache, cx: Int, cz: Int): Collection<BlockEntity>? {
        val chunk = chunkSource.getChunk(cx, cz, false)
        if (chunk == null || chunk is EmptyLevelChunk || chunk.blockEntities.isEmpty()) return null
        return chunk.blockEntities.values
    }

    fun clear(origin: Long) {
        if (stream.triangleCount > 0 || poses.opaque.count > 0 || poses.nonOpaque.count > 0) dynamicRevision++
        if (poses.particles.count > 0) particleRevision++
        if (viewerBody.triangleCount > 0) viewerRevision++
        dynamicEmitters.clear()
        stream.begin(origin)
        viewerBody.begin(origin)
        poses.clear()
    }

    fun appendDynamic(groups: FeatureGeometryGroups) {
        groups.owners = stream.owners
        groups.addStream(stream)
        groups.includePoses(poses)
    }

    fun appendParticles(groups: FeatureGeometryGroups) {
        groups.includeParticles(poses.particles)
    }

    fun appendViewer(groups: FeatureGeometryGroups) {
        groups.owners = viewerBody.owners
        groups.addStream(viewerBody)
    }
}

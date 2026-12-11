package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.gi.DynamicEmitters
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.gi.remapEmitterOrdinals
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
    private val beColumns = LongOpenHashSet()
    private val dirtyColumns = LongOpenHashSet()
    private val staticSections = Long2ObjectOpenHashMap<DirectFeatureStream>()
    private val staticVersions = Long2LongOpenHashMap()
    private val pendingStaticLights = Long2ObjectOpenHashMap<SectionLights>()
    private val staticLightBases = Long2IntOpenHashMap()
    private val dirtyStaticSections = LongOpenHashSet()
    private val sectionsAwaitingComposites = LongOpenHashSet()
    private var seededColumns = false
    var viewerBody = DirectFeatureStream()
        private set
    private var viewerScratch = DirectFeatureStream()
    val dynamicEmitters = DynamicEmitters()
    private var level: ClientLevel? = null
    var textureRevision = 0L
        private set
    var staticRevision = 0L
        private set
    var dynamicRevision = 0L
        private set
    var viewerRevision = 0L
        private set
    val posedTriangles: Int get() = poses.triangleCount
    val isEmpty: Boolean
        get() = stream.triangleCount == 0 && poses.triangleCount == 0 &&
            viewerBody.triangleCount == 0 && staticSections.isEmpty()

    fun onLevelChange(newLevel: ClientLevel?) {
        level = newLevel
        dynamicEmitters.clear()
        beColumns.clear()
        dirtyColumns.clear()
        dirtyStaticSections.clear()
        sectionsAwaitingComposites.clear()
        seededColumns = false
        if (staticSections.isNotEmpty()) {
            val keys = staticSections.keys.iterator()
            while (keys.hasNext()) pendingStaticLights.put(keys.nextLong(), SectionLights.EMPTY)
            staticSections.clear()
            staticVersions.clear()
            staticRevision++
        }
    }

    fun onColumnLoad(cx: Int, cz: Int) {
        val packed = ChunkPos.pack(cx, cz)
        beColumns.add(packed)
        dirtyColumns.add(packed)
    }

    fun onColumnUnload(cx: Int, cz: Int) {
        val packed = ChunkPos.pack(cx, cz)
        beColumns.remove(packed)
        dirtyColumns.remove(packed)
        removeStaticSectionsForColumn(cx, cz)
    }

    fun onDropUnloadedColumns(current: ClientLevel) {
        val chunkSource = current.chunkSource
        val iter = beColumns.longIterator()
        while (iter.hasNext()) {
            val packed = iter.nextLong()
            val cx = ChunkPos.getX(packed)
            val cz = ChunkPos.getZ(packed)
            val chunk = chunkSource.getChunk(cx, cz, false)
            if (chunk == null || chunk is EmptyLevelChunk) {
                iter.remove()
                dirtyColumns.remove(packed)
                removeStaticSectionsForColumn(cx, cz)
            }
        }
    }

    fun onBlockChanged(pos: BlockPos) {
        beColumns.add(ChunkPos.pack(pos))
        dirtyStaticSections.add(SectionPos.asLong(pos))
    }

    private val pinnedStaticTextures = IntOpenHashSet()

    fun retireTextures(closedIndices: IntArray) {
        if (closedIndices.isEmpty()) return
        textureRevision++
        dynamicEmitters.textureRevision++
        if (staticSections.isEmpty()) return
        val iter = staticSections.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val used = entry.value.textureIndices
            for (index in closedIndices) {
                if (used.contains(index)) {
                    dirtyStaticSections.add(entry.longKey)
                    break
                }
            }
        }
    }

    fun invalidateStaticSections() {
        dirtyColumns.addAll(beColumns)
        seededColumns = false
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
                sections.forEachReachableColumn { cx, cz ->
                    val packed = ChunkPos.pack(cx, cz)
                    beColumns.add(packed)
                    dirtyColumns.add(packed)
                }
            }
            refreshDirtyStaticSections(current, capture)
            syncStaticLights(sections)
        }

        val ox = dynamicScratch.originX
        val oy = dynamicScratch.originY
        val oz = dynamicScratch.originZ
        val stationary: DynamicEmitters.StationaryMark
        capture.beginWorld(dynamicScratch, posesScratch)
        try {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
                val chunkSource = current.chunkSource
                val colIter = beColumns.longIterator()
                while (colIter.hasNext()) {
                    val packed = colIter.nextLong()
                    val cx = ChunkPos.getX(packed)
                    val cz = ChunkPos.getZ(packed)
                    val entities = blockEntitiesOf(chunkSource, cx, cz)
                    if (entities == null) {
                        colIter.remove()
                        removeStaticSectionsForColumn(cx, cz)
                        continue
                    }
                    for (entity in entities) {
                        if (entity is BeaconBeamOwner || isStill(current, entity)) continue
                        val pos = entity.blockPos
                        if (!sections.isFeatureReachable(pos.x, pos.y, pos.z)) continue
                        capture.captureBlockEntity(entity, ox, oy, oz)
                    }
                }
                val globals = current.globallyRenderedBlockEntities.iterator()
                while (globals.hasNext()) {
                    val entity = globals.next()
                    if (entity.isRemoved) {
                        globals.remove()
                    } else if (entity is BeaconBeamOwner) {
                        capture.captureBlockEntity(entity, ox, oy, oz)
                    }
                }
            }
            stationary = DynamicEmitters.StationaryMark.of(dynamicScratch, posesScratch)
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
                capture.forEachWorldEntity { state ->
                    capture.captureWorldEntity(state, ox, oy, oz)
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
            !dynamicScratch.contentEquals(stream)) || !posesScratch.contentEquals(poses)
        if (dynamicChanged) {
            val prevStream = stream
            stream = dynamicScratch
            dynamicScratch = prevStream
            val prevPoses = poses
            poses = posesScratch
            posesScratch = prevPoses
            dynamicRevision++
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
        for (staticStream in staticSections.values) pinnedStaticTextures.addAll(staticStream.textureIndices)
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

    private fun refreshDirtyStaticSections(current: ClientLevel, capture: FeatureCapture) {
        val chunkSource = current.chunkSource
        if (sectionsAwaitingComposites.isNotEmpty() && capture.hasReadyComposite) {
            dirtyStaticSections.addAll(sectionsAwaitingComposites)
            sectionsAwaitingComposites.clear()
        }
        if (dirtyColumns.isNotEmpty()) {
            val colIter = dirtyColumns.longIterator()
            while (colIter.hasNext()) {
                val packed = colIter.nextLong()
                val cx = ChunkPos.getX(packed)
                val cz = ChunkPos.getZ(packed)
                val entities = blockEntitiesOf(chunkSource, cx, cz)
                if (entities == null) {
                    beColumns.remove(packed)
                    removeStaticSectionsForColumn(cx, cz)
                    continue
                }
                for (entity in entities) {
                    if (entity is BeaconBeamOwner || !isStill(current, entity)) continue
                    dirtyStaticSections.add(SectionPos.asLong(entity.blockPos))
                }
            }
            dirtyColumns.clear()
        }
        if (dirtyStaticSections.isEmpty()) return
        val startNanos = System.nanoTime()
        val secIter = dirtyStaticSections.longIterator()
        while (secIter.hasNext()) {
            val sectionKey = secIter.nextLong()
            secIter.remove()
            val cx = SectionPos.x(sectionKey)
            val sy = SectionPos.y(sectionKey)
            val cz = SectionPos.z(sectionKey)
            val entities = blockEntitiesOf(chunkSource, cx, cz)
            if (entities == null) {
                removeStatic(sectionKey)
                continue
            }
            val sectionStream = staticSections.get(sectionKey) ?: DirectFeatureStream()
            sectionStream.begin(sectionKey)
            val missesBefore = capture.compositeMisses
            capture.beginWorld(sectionStream, poses = null)
            try {
                for (entity in entities) {
                    if (entity is BeaconBeamOwner || SectionPos.blockToSectionCoord(entity.blockPos.y) != sy) continue
                    if (!isStill(current, entity)) continue
                    capture.captureBlockEntity(
                        entity,
                        sectionStream.originX,
                        sectionStream.originY,
                        sectionStream.originZ,
                        cullByDistance = false,
                    )
                }
            } finally {
                capture.endWorld()
            }
            if (capture.compositeMisses != missesBefore) sectionsAwaitingComposites.add(sectionKey)
            if (sectionStream.triangleCount > 0) {
                staticSections.put(sectionKey, sectionStream)
                staticVersions.put(sectionKey, ++staticRevision)
                pendingStaticLights.put(sectionKey, SectionLights.collect(sectionStream))
            } else {
                removeStatic(sectionKey)
            }
            if (System.nanoTime() - startNanos >= STATIC_REFRESH_BUDGET_NANOS) break
        }
    }

    private fun syncStaticLights(sections: TerrainSections) {
        val iter = pendingStaticLights.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val ordinals = sections.featureLightArena.planOrdinals(entry.longKey, entry.value)
            val base = sections.featureLightArena.replace(entry.longKey, entry.value)
            if (ordinals != null) {
                staticSections[entry.longKey]?.let { stream ->
                    for (bucket in listOf(stream.opaque, stream.nonOpaque)) {
                        remapEmitterOrdinals(bucket.quadRecords, bucket.quadCount, ordinals)
                        remapEmitterOrdinals(bucket.tailRecords, bucket.tailCount, ordinals)
                    }
                }
            }
            if (base == 0) staticLightBases.remove(entry.longKey) else staticLightBases.put(entry.longKey, base)
        }
        pendingStaticLights.clear()
    }

    /** The light id of the first emitter of the static section at [sectionKey], or 0 when it has none. */
    fun staticLightBase(sectionKey: Long): Int = staticLightBases.get(sectionKey)

    private fun removeStaticSectionsForColumn(cx: Int, cz: Int) {
        if (staticSections.isEmpty()) return
        var removed = false
        val iter = staticSections.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val key = iter.next().longKey
            if (SectionPos.x(key) == cx && SectionPos.z(key) == cz) {
                iter.remove()
                staticVersions.remove(key)
                dirtyStaticSections.remove(key)
                pendingStaticLights.put(key, SectionLights.EMPTY)
                removed = true
            }
        }
        if (removed) staticRevision++
    }

    private fun removeStatic(sectionKey: Long) {
        if (staticSections.remove(sectionKey) == null) return
        staticVersions.remove(sectionKey)
        pendingStaticLights.put(sectionKey, SectionLights.EMPTY)
        staticRevision++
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

    fun record(origin: Long, fill: (DirectFeatureStream, GpuPoseStream) -> Unit) {
        val hadDynamic = stream.triangleCount > 0 || poses.triangleCount > 0
        val hadViewer = viewerBody.triangleCount > 0
        clearGeometry(origin)
        fill(stream, poses)
        dynamicEmitters.finish()
        if (hadDynamic || stream.triangleCount > 0 || poses.triangleCount > 0) dynamicRevision++
        if (hadViewer || viewerBody.triangleCount > 0) viewerRevision++
    }

    fun clear(origin: Long) {
        val hadDynamic = stream.triangleCount > 0 || poses.triangleCount > 0
        val hadViewer = viewerBody.triangleCount > 0
        dynamicEmitters.clear()
        clearGeometry(origin)
        if (hadDynamic) dynamicRevision++
        if (hadViewer) viewerRevision++
    }

    private fun clearGeometry(origin: Long) {
        stream.begin(origin)
        viewerBody.begin(origin)
        poses.clear()
    }

    val staticSectionCount: Int get() = staticSections.size

    /** The capture version of the static section at [sectionKey], or 0 when it holds no static geometry. */
    fun staticVersion(sectionKey: Long): Long = staticVersions.get(sectionKey)

    fun forEachStaticSection(visit: (sectionKey: Long, version: Long, stream: DirectFeatureStream) -> Unit) {
        val iter = staticSections.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            visit(entry.longKey, staticVersions.get(entry.longKey), entry.value)
        }
    }

    fun appendDynamic(groups: FeatureGeometryGroups) {
        groups.addStream(stream)
        groups.includePoses(poses)
    }

    fun appendViewer(groups: FeatureGeometryGroups) {
        groups.addStream(viewerBody)
    }

    private companion object {
        const val STATIC_REFRESH_BUDGET_NANOS = 2_000_000L
    }
}

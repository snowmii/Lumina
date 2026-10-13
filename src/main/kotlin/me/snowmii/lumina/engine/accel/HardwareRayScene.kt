package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.core.SectionPos
import net.minecraft.core.BlockPos
import net.minecraft.world.level.chunk.EmptyLevelChunk
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.BitSet
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import me.snowmii.lumina.engine.accel.streaming.RadialColumnScan
import me.snowmii.lumina.engine.accel.streaming.EnteringColumnScan
import me.snowmii.lumina.engine.accel.streaming.blockEditSections


internal fun reachabilityCullingEnabled(): Boolean =
    System.getProperty("lumina.culling.reachability", "true").toBoolean()

/** HW BLAS input: compact packed section triangles. */
data class SectionAccelBuild(val key: Long, val revision: Int, val epoch: Long)

data class SectionAccelArrays(
    val vertices: FloatArray,
    /** Packed [TriangleRecord]s, [TriangleRecord.UINTS] words per triangle, opaque prefix first. */
    val attrs: IntArray,
    val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
    /** Temporary section ownership while a full chunk column is partitioned. */
    val sourceSections: LongArray? = null,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    companion object {
        val EMPTY = SectionAccelArrays(FloatArray(0), IntArray(0), 0, 0)
    }
}

data class PreparedBlas(
    val vertices: FloatArray,
    /** Placement references; direct fallback triangles use their own index without an array. */
    val opaqueTriCount: Int,
    val geometryCounts: IntArray,
) {
    val triangleCount: Int get() = geometryCounts.sum()
    companion object { val EMPTY = PreparedBlas(FloatArray(0), 0, IntArray(0)) }
}

internal fun prepareBlas(accel: SectionAccelArrays): PreparedBlas {
    val opaqueCount = accel.opaqueTriCount
    val nonOpaqueCount = accel.nonOpaqueTriCount
    val counts = when {
        opaqueCount > 0 && nonOpaqueCount > 0 -> intArrayOf(opaqueCount, nonOpaqueCount)
        opaqueCount > 0 -> intArrayOf(opaqueCount)
        else -> intArrayOf(nonOpaqueCount)
    }
    return PreparedBlas(accel.vertices, opaqueCount, counts)
}

internal fun supersedes(
    currentSourceRevision: Long,
    currentRevision: Int,
    incomingSourceRevision: Long,
    incomingRevision: Int,
): Boolean = currentSourceRevision > incomingSourceRevision ||
    currentSourceRevision == incomingSourceRevision && currentRevision >= incomingRevision


internal data class AccelerationSelection(
    val pendingUploads: List<SectionBuildPacket>,
    val pendingRetires: List<Long>,
    val hasPendingWork: Boolean,
    /** Null keeps the last GPU snapshot while replacement topology computes. */
    val reachableSections: Set<Long>?,
)

/** Host-side HW ray scene: section mesh capture → BLAS inputs. */
class HardwareRayScene(reachabilityExecutor: Executor = ForkJoinPool.commonPool()) : AutoCloseable {
    private val cachedSections = ConcurrentHashMap<Long, HwSectionUpdate>()
    private val latestCaptureStarts = ConcurrentHashMap<Long, Long>()
    private val pendingCaptures = ConcurrentHashMap.newKeySet<Long>()
    private val publicationLock = Any()
    private val sectionColumns = SectionColumnIndex()
    private val editBatches = HashMap<Long, EditBatch>()
    private var nextEditBatch = 0L

    private class EditBatch(val id: Long) {
        val minimumSources = HashMap<Long, Long>()
        val updates = HashMap<Long, HwSectionUpdate>()
    }

    private fun discardEditBatch(key: Long) {
        val batch = editBatches[key] ?: return
        for (member in batch.minimumSources.keys) editBatches.remove(member)
        buildScheduler.releaseBuilds(batch.minimumSources.keys)
    }

    /** Called before section compilation is queued for a block edit. Keep the old scene until all faces arrive. */
    internal fun markBlockChanged(pos: BlockPos) {
        val affected = blockEditSections(pos.x, pos.y, pos.z)
        val mc = runCatching { Minecraft.getInstance() }.getOrNull()
        val camera = mc?.gameRenderer?.mainCamera()
        if (camera != null && camera.isInitialized) {
            val camPos = camera.position()
            val camKey = SectionPos.asLong(
                SectionPos.blockToSectionCoord(camPos.x),
                SectionPos.blockToSectionCoord(camPos.y),
                SectionPos.blockToSectionCoord(camPos.z)
            )
            if (camKey in affected) {
                reachability.invalidateCamera()
            }
        } else {
            reachability.invalidateCamera()
        }
        synchronized(publicationLock) {
            val keys = affected.filter { cachedSections.containsKey(it) }
            if (keys.isEmpty()) return
            val merged = EditBatch(++nextEditBatch)
            for (key in keys) {
                val previous = editBatches[key] ?: continue
                merged.minimumSources.putAll(previous.minimumSources)
                merged.updates.putAll(previous.updates)
            }
            // A newer edit can supersede one member of an already prepared, unpublished batch.
            // Carry the other members forward so the old incomplete group cannot strand them.
            for (key in keys) {
                for (member in buildScheduler.pendingBatchKeys(key)) {
                    val current = cachedSections[member] ?: continue
                    if (member !in merged.minimumSources) {
                        merged.minimumSources[member] = current.sourceRevision
                        merged.updates[member] = current
                    }
                }
            }
            for (key in keys) {
                val source = maxOf(cachedSections[key]?.sourceRevision ?: Long.MIN_VALUE,
                    latestCaptureStarts[key]?.takeUnless { it == Long.MAX_VALUE } ?: Long.MIN_VALUE)
                merged.minimumSources[key] = source
                merged.updates.remove(key)
            }
            for (key in merged.minimumSources.keys) editBatches[key] = merged
            buildScheduler.holdBuilds(merged.minimumSources.keys)
        }
    }

    internal fun <T> withStableUpdates(block: () -> T): T {
        val lockWait = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.SCENE_LOCK)
        synchronized(publicationLock) {
            lockWait.close()
            return block()
        }
    }
    private val recaptureQueue = ConcurrentLinkedQueue<Long>()
    private val queuedRecaptures = ConcurrentHashMap.newKeySet<Long>()
    private val nextRevision = AtomicInteger()
    // Production admission uses measured CPU/GPU time. Uncalibrated staging/work
    // units must not impose a second, hidden throughput limit on that allowance.
    internal val buildScheduler = AccelerationBuildScheduler(
        maxRetiresPerFrame = SceneAcceleration.MAX_BLAS_BUILDS_PER_FRAME,
        maxWorkUnitsPerFrame = Long.MAX_VALUE,
    )
    private val connectivityIndex = SectionConnectivityIndex()
    private val loadedDomainCache = LoadedSectionDomainCache()
    private val reachability = ReachabilityTracker()

    @Volatile private var revision = 0L
    @Volatile private var invalidate = false

    private var level: Any? = null
    private var cameraSection = Long.MIN_VALUE
    private var scannedRadius = -1
    private val radialScan = RadialColumnScan()
    private val pendingEnteringColumns = EnteringColumnScan()
    private val evictAffectedScratch = it.unimi.dsi.fastutil.longs.LongArrayList()
    private var emptySelection: AccelerationSelection? = null
    private var evictionRadius = -1

    fun consumeInvalidate(): Boolean {
        if (!invalidate) return false
        invalidate = false
        return true
    }

    /** Capture all heights of chunk columns inside the horizontal cache radius. */
    fun wantsSection(sectionPos: SectionPos): Boolean {
        val mc = Minecraft.getInstance()
        val camera = mc.gameRenderer.mainCamera()
        val camPos = if (camera.isInitialized) {
            camera.position()
        } else {
            mc.player?.position()
        } ?: return true
        return inKeepRange(
            sectionPos.x(), sectionPos.z(),
            SectionPos.blockToSectionCoord(camPos.x),
            SectionPos.blockToSectionCoord(camPos.z),
            cacheRadius(),
        )
    }

    internal fun markUncompiled(sectionKey: Long) {
        synchronized(publicationLock) {
            val update = cachedSections[sectionKey] ?: return
            latestCaptureStarts[sectionKey] = Long.MAX_VALUE
            pendingCaptures.add(sectionKey)
            editBatches[sectionKey]?.updates?.remove(sectionKey)
            // Raster section reset/delete is not a replacement mesh. Keep the published
            // terrain and occupancy while recompilation runs; only an actual empty capture,
            // world unload, or horizon eviction may remove its BLAS.
            update.needsRebuild = true
            queueRecapture(sectionKey)
            revision++
        }
    }

    internal fun markCaptureStarted(sectionKey: Long, sourceRevision: Long) {
        synchronized(publicationLock) {
            if (!withinPublicationRange(SectionPos.x(sectionKey), SectionPos.z(sectionKey))) return
            if (cachedSections[sectionKey]?.sourceRevision?.let { it >= sourceRevision } == true) return
            latestCaptureStarts.compute(sectionKey) { _, current ->
                if (current == Long.MAX_VALUE) sourceRevision else maxOf(current ?: Long.MIN_VALUE, sourceRevision)
            }
            sectionColumns.add(sectionKey)
            editBatches[sectionKey]?.let { batch ->
                val prepared = batch.updates[sectionKey]
                if (prepared != null && prepared.sourceRevision < sourceRevision) batch.updates.remove(sectionKey)
            }
            pendingCaptures.add(sectionKey)
        }
    }

    internal fun capture(sectionPos: SectionPos, capture: SectionCapture) {
        val key = sectionPos.asLong()
        val fallbackSignature = packedTrianglesSignature(capture.fallback)
        val alreadyCurrent = synchronized(publicationLock) {
            val sourceRevision = capture.canonical.sourceRevision
            if (sourceRevision != Long.MIN_VALUE && latestCaptureStarts[key]?.let { it > sourceRevision } == true) {
                return@synchronized true
            }
            val observed = cachedSections[key] ?: return@synchronized false
            if (sourceRevision != Long.MIN_VALUE && observed.sourceRevision >= sourceRevision) {
                return@synchronized true
            }
            val identical = key !in editBatches && observed.epoch == capture.epoch &&
                observed.fallbackSignature == fallbackSignature &&
                observed.connectivity == capture.connectivity
            if (identical) {
                observed.sourceRevision = maxOf(observed.sourceRevision, capture.canonical.sourceRevision)
                observed.needsRebuild = false
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
            }
            identical
        }
        if (alreadyCurrent) return

        val captureRevision = nextRevision.incrementAndGet()
        // BLAS geometry lives entirely in fallback (canonical already expanded+merged there).
        // Publishing placements again would double-emit every baked quad.
        val blasGeometry = SectionGeometry.EMPTY
        val accel = packHwSectionAccel(capture.fallback)
        val update = HwSectionUpdate(
            capture.epoch,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            blasGeometry, capture.connectivity, fallbackSignature,
            accel,
            capture.canonical.sourceRevision, captureRevision,
        )
        val buildRevision = nextRevision.incrementAndGet()
        val packet = prepareSectionPacket(
            update, sectionPos.x(), sectionPos.y(), sectionPos.z(),
            buildRevision, capture.epoch,
        )
        update.selectedBuild = SelectedSectionBuild(null, packet)

        val published = synchronized(publicationLock) {
            if (!withinPublicationRange(update.x, update.z)) return@synchronized false
            if (update.sourceRevision != Long.MIN_VALUE &&
                latestCaptureStarts[key]?.let { it > update.sourceRevision } == true
            ) return@synchronized false
            val batch = editBatches[key]
            if (batch != null) {
                if (update.sourceRevision <= batch.minimumSources.getValue(key)) return@synchronized false
                batch.updates[key] = update
                if (batch.updates.size != batch.minimumSources.size) return@synchronized false
                return@synchronized GeometryStore.withCurrentEpoch(capture.epoch) {
                    if (batch.updates.values.any { it.epoch != capture.epoch }) return@withCurrentEpoch false
                    for ((sectionKey, replacement) in batch.updates) {
                        cachedSections.put(sectionKey, replacement)
                        sectionColumns.add(sectionKey)
                        connectivityIndex.put(sectionKey, replacement.connectivity)
                        reachability.onSectionPublished(sectionKey)
                        val batchedPacket = checkNotNull(replacement.selectedBuild).packet.copy(
                            publicationBatch = batch.id, publicationBatchSize = batch.updates.size,
                            revision = nextRevision.incrementAndGet(),
                        )
                        replacement.selectedBuild = SelectedSectionBuild(null, batchedPacket)
                        buildScheduler.offerBuild(batchedPacket)
                        pendingCaptures.remove(sectionKey)
                        queuedRecaptures.remove(sectionKey)
                        editBatches.remove(sectionKey)
                    }
                    buildScheduler.releaseBuilds(batch.minimumSources.keys)
                    revision++
                    true
                } ?: false
            }
            val accepted = GeometryStore.withCurrentEpoch(capture.epoch) {
                var changed = false
                cachedSections.compute(key) { _, current ->
                    if (current != null && supersedes(
                        current.sourceRevision, current.revision, update.sourceRevision, captureRevision,
                    )) return@compute current
                    connectivityIndex.put(key, update.connectivity)
                    reachability.onSectionPublished(key)
                    changed = true
                    update
                }
                changed
            } ?: false
            if (accepted) {
                sectionColumns.add(key)
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
                buildScheduler.offerBuild(packet)
                revision++
            }
            accepted
        }
        if (!published) return
    }

    fun upload(): Boolean {
        val currentLevel = Minecraft.getInstance().level
        if (currentLevel == null) {
            return clearSceneState()
        }
        if (level !== currentLevel) {
            clearSceneState()
            level = currentLevel
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD_RECAPTURE).use {
            drainRecaptures(currentLevel)
        }

        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        val cRadius = cacheRadius()
        val newCameraSection = SectionPos.asLong(cameraX, 0, cameraZ)
        val previousCameraSection = cameraSection
        val cameraMoved = previousCameraSection != newCameraSection

        synchronized(publicationLock) {
            cameraSection = newCameraSection
            if (cameraMoved || evictionRadius != cRadius) {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD_EVICT).use {
                    evictOutsideKeepRange(cameraX, cameraZ, cRadius)
                }
                evictionRadius = cRadius
            }
        }

        if (cameraMoved || radius != scannedRadius) {
            val previous = previousCameraSection
            if (previous != Long.MIN_VALUE && radius == scannedRadius &&
                kotlin.math.abs(cameraX - SectionPos.x(previous)) <= 1 &&
                kotlin.math.abs(cameraZ - SectionPos.z(previous)) <= 1
            ) {
                val previousX = SectionPos.x(previous)
                val previousZ = SectionPos.z(previous)
                pendingEnteringColumns.move(previousX, previousZ, cameraX, cameraZ, radius)
            } else {
                pendingEnteringColumns.clear()
                radialScan.reset(cameraX, cameraZ, radius)
            }
            scannedRadius = radius
        }

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD_SCAN).use {
            pendingEnteringColumns.drain(4) { sx, sz ->
                for (sy in currentLevel.minSectionY until currentLevel.maxSectionY) {
                    checkOrQueueSection(currentLevel, sx, sy, sz)
                }
            }

            if (pendingEnteringColumns.isEmpty) {
                radialScan.drain(2) { sx, sz ->
                    if (inKeepRange(sx, sz, cameraX, cameraZ, radius)) {
                        for (sy in currentLevel.minSectionY until currentLevel.maxSectionY) {
                            checkOrQueueSection(currentLevel, sx, sy, sz)
                        }
                    }
                }
            }
        }

        return false
    }

    internal fun evictOutsideKeepRange(cameraX: Int, cameraZ: Int, radius: Int) {
        synchronized(publicationLock) {
            evictAffectedScratch.clear()
            sectionColumns.evict(cameraX, cameraZ, radius) { key ->
                if (cachedSections.remove(key) != null) {
                    evictAffectedScratch.add(key)
                    connectivityIndex.remove(key)
                }
                latestCaptureStarts.remove(key)
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
            }
            for (i in 0 until evictAffectedScratch.size) {
                val key = evictAffectedScratch.getLong(i)
                discardEditBatch(key)
                buildScheduler.offerRetire(key)
            }
            if (!evictAffectedScratch.isEmpty) {
                revision++
            }
        }
    }

    fun onLevelChange(newLevel: net.minecraft.client.multiplayer.ClientLevel?) {
        synchronized(publicationLock) {
            clearSceneState()
            level = newLevel
        }
    }

    /** Clears CPU-side scene state and requests GPU acceleration invalidation. Returns true when state was live. */
    private fun clearSceneState(): Boolean {
        val hadWorld = level != null || cachedSections.isNotEmpty()
        level = null
        cameraSection = Long.MIN_VALUE
        cachedSections.clear()
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        pendingEnteringColumns.clear()
        buildScheduler.clear()
        invalidate = true
        revision++
        return hadWorld
    }

    internal fun accelerationSelection(
        cameraX: Int,
        cameraY: Int,
        cameraZ: Int,
        currentResidentKeys: Set<Long> = emptySet(),
        isResidentUpToDate: (key: Long, revision: Int) -> Boolean = { _, _ -> false },
        availableTransientBytes: Long = Long.MAX_VALUE,
        currentEpoch: Long = GeometryStore.epoch(),
        triangleAllowance: Int = SceneAcceleration.MAX_BLAS_TRIANGLES_PER_FRAME,
    ): AccelerationSelection {
        val radius = LuminaConfig.accelSectionRadius
        val cameraKey = SectionPos.asLong(cameraX, cameraY, cameraZ)
        val cameraPosition = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val currentLevel = level as? net.minecraft.client.multiplayer.ClientLevel
        val reachabilityEnabled = reachabilityCullingEnabled()
        val airReachability = currentLevel?.takeIf { reachabilityEnabled }?.let { lvl ->
            val chunks = lvl.chunkSource
            val domain = loadedDomainCache.get(
                lvl, (chunks as LoadedChunkRevision).`lumina$getLoadedChunksRevision`(), cameraKey, radius,
                lvl.minSectionY until lvl.maxSectionY, chunks::hasChunk,
            )
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_REACHABILITY).use {
                reachability.view(lvl, cameraPosition.x, cameraPosition.y, cameraPosition.z, cameraKey, domain, connectivityIndex)
            }
        }
        val topologyReady = !reachabilityEnabled || currentLevel == null || airReachability != null
        val reachable = airReachability?.sections
        val airDistances = airReachability?.distances
        val schedule = buildScheduler.schedule(
            cameraSectionX = cameraX,
            cameraSectionY = cameraY,
            cameraSectionZ = cameraZ,
            sectionRadius = radius,
            reachableSections = reachable,
            currentResidentKeys = currentResidentKeys,
            isResidentUpToDate = isResidentUpToDate,
            availableTransientBytes = availableTransientBytes,
            currentEpoch = currentEpoch,
            airDistances = airDistances,
            topologyReady = topologyReady,
            triangleAllowance = triangleAllowance,
        )
        if (topologyReady && !buildScheduler.hasPendingWork() && schedule === FrameSchedule.EMPTY) {
            emptySelection?.takeIf { it.reachableSections === reachable }?.let { return it }
        }
        val selection = AccelerationSelection(
            pendingUploads = schedule.builds,
            pendingRetires = schedule.retires,
            hasPendingWork = !topologyReady || buildScheduler.hasPendingWork(),
            reachableSections = reachable,
        )
        if (!selection.hasPendingWork) emptySelection = selection
        return selection
    }

    private fun clearReachabilityState() {
        connectivityIndex.clear()
        reachability.clear()
        loadedDomainCache.clear()
        radialScan.clear()
        scannedRadius = -1
        emptySelection = null
    }

    /** Drop captures when model/atlas epoch changes; old captures must never cross epochs. */
    fun invalidateGeometryEpoch() {
        cachedSections.clear()
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        buildScheduler.clear()
        invalidate = true
        revision++
    }

    fun releaseCpuAfterAccel(accelerated: Collection<SectionAccelBuild>) {
        buildScheduler.acknowledgeBuilds(accelerated)
        for (built in accelerated) {
            if (buildScheduler.getPendingBuild(built.key) != null) continue
            val update = cachedSections[built.key] ?: continue
            if (update.epoch == built.epoch && update.revision <= built.revision) {
                update.uploadPending = false
                update.selectedBuild = null
            }
        }
    }

    fun requestRecapture(culledKeys: Collection<Long>) {
        buildScheduler.acknowledgeRetires(culledKeys)
        for (key in culledKeys) {
            // Sections retain CPU geometry. Reuse it when reachability returns,
            // preserving any newer packet published while this retirement was in flight.
            if (buildScheduler.getPendingBuild(key) != null) continue
            val update = cachedSections[key] ?: continue
            val packet = update.selectedBuild?.packet ?: prepareSectionPacket(
                update, update.x, update.y, update.z,
                nextRevision.incrementAndGet(), update.epoch,
            )
            if (packet.prepared.triangleCount > 0) buildScheduler.offerBuild(packet.copy(publicationBatch = 0L, publicationBatchSize = 1))
        }
    }

    fun refreshAccelRadius() {
        Minecraft.getInstance().level ?: return
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        pendingEnteringColumns.clear()
        radialScan.reset(cameraX, cameraZ, radius)
        scannedRadius = radius
    }

    override fun close() {
        cachedSections.clear()
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        buildScheduler.clear()
        level = null
        cameraSection = Long.MIN_VALUE
        invalidate = true
        revision++
    }

    private fun keepRadius(): Int = LuminaConfig.accelSectionRadius
    private fun cacheRadius(): Int = keepRadius() + 4

    /** Called under publicationLock; late workers cannot reintroduce evicted horizon sections. */
    private fun withinPublicationRange(sectionX: Int, sectionZ: Int): Boolean =
        cameraSection == Long.MIN_VALUE || inKeepRange(sectionX, sectionZ,
            SectionPos.x(cameraSection), SectionPos.z(cameraSection), cacheRadius())

    private fun cacheEmptySection(sx: Int, sy: Int, sz: Int) {
        val key = SectionPos.asLong(sx, sy, sz)
        val captureRevision = nextRevision.incrementAndGet()
        val epoch = GeometryStore.epoch()
        val update = HwSectionUpdate(
            epoch = epoch,
            x = sx, y = sy, z = sz,
            geometry = SectionGeometry.EMPTY,
            connectivity = FULL_FACE_CONNECTIVITY,
            fallbackSignature = PackedTrianglesSignature(0, 0, 0),
            accel = SectionAccelArrays.EMPTY,
            sourceRevision = Long.MIN_VALUE,
            revision = captureRevision,
            uploadPending = false,
        )
        synchronized(publicationLock) {
            if (cachedSections.putIfAbsent(key, update) == null) {
                sectionColumns.add(key)
                revision++
            }
            queuedRecaptures.remove(key)
        }
    }

    private fun checkOrQueueSection(
        level: net.minecraft.client.multiplayer.ClientLevel,
        sx: Int, sy: Int, sz: Int,
    ) {
        val key = SectionPos.asLong(sx, sy, sz)
        val cached = cachedSections[key]
        if (cached != null) {
            if (cached.accel.triangleCount > 0 && buildScheduler.getPendingBuild(key) == null) {
                val packet = cached.selectedBuild?.packet ?: prepareSectionPacket(
                    cached, sx, sy, sz,
                    nextRevision.incrementAndGet(), cached.epoch,
                )
                if (packet.prepared.triangleCount > 0) {
                    buildScheduler.offerBuild(packet.copy(publicationBatch = 0L, publicationBatchSize = 1))
                    revision++
                }
            }
            return
        }

        if (level.isOutsideBuildHeight(SectionPos.sectionToBlockCoord(sy)) ||
            sy < level.minSectionY || sy >= level.maxSectionY) {
            return
        }

        if (!level.chunkSource.hasChunk(sx, sz)) {
            return
        }

        val chunk = level.getChunk(sx, sz)
        if (chunk is EmptyLevelChunk) {
            return
        }
        val sectionIndex = chunk.getSectionIndexFromSectionY(sy)
        val sections = chunk.sections
        if (sectionIndex in sections.indices) {
            val levelSection = sections[sectionIndex]
            if (levelSection.hasOnlyAir()) {
                cacheEmptySection(sx, sy, sz)
                return
            }
        }

        val viewArea = Minecraft.getInstance().levelRenderer.viewArea()
        val renderSection = (viewArea as? me.snowmii.lumina.mixin.ViewAreaAccessor)?.`lumina$getRenderSection`(key)
        if (renderSection != null) {
            val mesh = renderSection.sectionMesh.get()
            if (mesh == CompiledSectionMesh.UNCOMPILED) {
                return
            }
        }

        queueRecapture(key)
    }

    private fun inKeepRange(
        x: Int, z: Int,
        cameraX: Int, cameraZ: Int,
        radius: Int,
    ): Boolean =
        kotlin.math.abs(x - cameraX) <= radius &&
            kotlin.math.abs(z - cameraZ) <= radius

    private fun queueRecapture(sectionKey: Long) {
        if (!queuedRecaptures.add(sectionKey)) return
        recaptureQueue += sectionKey
    }

    private fun drainRecaptures(level: net.minecraft.client.multiplayer.ClientLevel) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        val budget = 1
        var submitted = 0
        while (submitted < budget) {
            val key = recaptureQueue.poll() ?: break
            queuedRecaptures.remove(key)
            val x = SectionPos.x(key)
            val y = SectionPos.y(key)
            val z = SectionPos.z(key)
            if (!inKeepRange(x, z, cameraX, cameraZ, radius)) continue
            if (cachedSections[key]?.needsRebuild == false) continue
            if (level.isOutsideBuildHeight(SectionPos.sectionToBlockCoord(y)) || y < level.minSectionY || y >= level.maxSectionY) continue
            if (!level.chunkSource.hasChunk(x, z)) continue
            level.setSectionRangeDirty(x, y, z, x, y, z)
            submitted++
        }
    }

    private fun prepareSectionPacket(
        update: HwSectionUpdate?,
        sectionX: Int,
        sectionY: Int,
        sectionZ: Int,
        revision: Int,
        epoch: Long,
        accel: SectionAccelArrays = update?.accel ?: SectionAccelArrays.EMPTY,
    ): SectionBuildPacket {
        val key = SectionPos.asLong(sectionX, sectionY, sectionZ)
        val emptyBounds = computeSectionDebugBounds(sectionX, sectionY, sectionZ, 0)
        fun emptyPacket() = SectionBuildPacket(
            key = key,
            epoch = epoch,
            sectionX = sectionX,
            sectionY = sectionY,
            sectionZ = sectionZ,
            accel = SectionAccelArrays.EMPTY,
            prepared = PreparedBlas.EMPTY,
            sourceRevision = revision.toLong(),
            geometry = SectionGeometry.EMPTY,
            revision = revision,
            sizing = BlasSizing.EMPTY,
            cost = AccelerationBuildCost.EMPTY,
            debugBounds = emptyBounds,
        )
        if (update == null || update.epoch != epoch) return emptyPacket()

        val prepared = prepareBlas(accel)
        if (prepared.triangleCount == 0) return emptyPacket()

        val opacity = OpacityMicromapData.bake(prepared, accel,
            me.snowmii.lumina.engine.material.AtlasAlphaMask.current)
        val sizing = BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount, opacity = opacity)
        val cost = BlasSizer.computeCost(
            prepared, accel.attrs.size, sizing, opacity = opacity,
        )
        return SectionBuildPacket(
            key = key,
            epoch = epoch,
            sectionX = sectionX,
            sectionY = sectionY,
            sectionZ = sectionZ,
            accel = accel,
            prepared = prepared,
            sourceRevision = revision.toLong(),
            geometry = update.geometry,
            revision = revision,
            sizing = sizing,
            cost = cost,
            opacity = opacity,
            debugBounds = computeSectionDebugBounds(
                sectionX, sectionY, sectionZ, prepared.triangleCount, prepared.vertices,
            ),
        )
    }

    private class HwSectionUpdate(
        val epoch: Long,
        val x: Int,
        val y: Int,
        val z: Int,
        val geometry: SectionGeometry,
        @Volatile var connectivity: Long,
        val fallbackSignature: PackedTrianglesSignature,
        val accel: SectionAccelArrays,
        var sourceRevision: Long,
        val revision: Int,
        var uploadPending: Boolean = true,
    ) {
        val key: Long get() = SectionPos.asLong(x, y, z)
        @Volatile var selectedBuild: SelectedSectionBuild? = null
        @Volatile var needsRebuild = false
    }

    private class SelectedSectionBuild(val retained: BitSet?, val packet: SectionBuildPacket)
}

// ponytail: compact hashes avoid retaining fallback CPU triangles; use a full digest if collisions ever reproduce.
internal data class PackedTrianglesSignature(val count: Int, val dataHash: Int, val metaHash: Int)

internal fun packedTrianglesSignature(triangles: PackedTriangles) = PackedTrianglesSignature(
    triangles.count,
    triangles.posUvLight.contentHashCode(),
    triangles.meta.contentHashCode(),
)

/** Expand packed section tris into section-local BLAS verts + non-opaque attrs. */
internal fun packHwSectionAccel(packed: PackedTriangles): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0
    var nonOpaqueCount = 0
    for (i in 0..<packed.count) {
        if (PackedTriangles.opaque(packed.meta[i])) opaqueCount++ else nonOpaqueCount++
    }
    val vertices = FloatArray((opaqueCount + nonOpaqueCount) * 9)
    val attrs = IntArray((opaqueCount + nonOpaqueCount) * TriangleRecord.UINTS)
    val normal = FloatArray(3)
    var opaqueIndex = 0
    var nonOpaqueIndex = opaqueCount
    for (i in 0..<packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val d = packed.posUvLight
        val meta = packed.meta[i]
        val opaque = PackedTriangles.opaque(meta)
        val out = if (opaque) opaqueIndex++ else nonOpaqueIndex++
        System.arraycopy(d, base, vertices, out * 9, 9)
        TriangleRecord.geometricNormal(
            d[base], d[base + 1], d[base + 2],
            d[base + 3], d[base + 4], d[base + 5],
            d[base + 6], d[base + 7], d[base + 8],
            normal,
        )
        TriangleRecord.write(
            attrs,
            out * TriangleRecord.UINTS,
            TriangleRecord.layerOf(PackedTriangles.translucent(meta), PackedTriangles.cutout(meta)),
            d[base + 9], d[base + 10],
            d[base + 11], d[base + 12],
            d[base + 13], d[base + 14],
            normal[0], normal[1], normal[2],
            emissionLevel = d[base + 15],
            tintR = d[base + 16], tintG = d[base + 17], tintB = d[base + 18],
        )
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

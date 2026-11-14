package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.core.SectionPos
import net.minecraft.core.BlockPos
import net.minecraft.world.level.chunk.EmptyLevelChunk
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import me.snowmii.lumina.engine.accel.streaming.RadialColumnScan
import me.snowmii.lumina.engine.accel.streaming.EnteringColumnScan
import me.snowmii.lumina.engine.accel.streaming.blockEditSections
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet


internal fun reachabilityCullingEnabled(): Boolean =
    System.getProperty("lumina.culling.reachability", "true").toBoolean()

data class SectionAccelBuild(val key: Long, val revision: Int, val epoch: Long)

data class SectionAccelArrays(
    val vertices: FloatArray,
    val attrs: IntArray,
    val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
    val mediumCells: IntArray? = null,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    fun mayContainGlass(): Boolean {
        if (attrs.isEmpty()) return true
        for (t in opaqueTriCount until triangleCount) {
            if (attrs[t * TriangleRecord.UINTS + 6] and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_TRANSLUCENT) return true
        }
        return false
    }
    companion object {
        val EMPTY = SectionAccelArrays(FloatArray(0), IntArray(0), 0, 0)
    }
}

data class PreparedBlas(
    val vertices: FloatArray,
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
    val reachableSections: Set<Long>?,
)

class HardwareRayScene(
    private val pendingCpuLimit: Long = minOf(Runtime.getRuntime().maxMemory() / 12, 384L shl 20),
    private val warmCpuLimit: Long = minOf(Runtime.getRuntime().maxMemory() / 64, 64L shl 20),
) : AutoCloseable {
    private val cachedSections = ConcurrentHashMap<Long, HwSectionUpdate>()
    private val emissiveSections = Long2ObjectOpenHashMap<HwSectionUpdate>()
    var emissiveRevision = 0L; private set
    private val latestCaptureStarts = ConcurrentHashMap<Long, Long>()
    private val pendingCaptures = ConcurrentHashMap.newKeySet<Long>()
    @Volatile private var debugCapture: DebugCapture? = null
    internal val hasDebugCapture: Boolean get() = debugCapture != null

    private class DebugCapture(val key: Long, val signature: PackedTrianglesSignature) {
        @Volatile var vertices: FloatArray? = null
    }
    private val publicationLock = Any()
    private val sectionColumns = SectionColumnIndex()
    private val editBatches = HashMap<Long, EditBatch>()
    private var nextEditBatch = 0L
    private val cpuBuilds = Long2ObjectOpenHashMap<SectionBuildPacket>()
    private val pendingCpuKeys = LongLinkedOpenHashSet()
    private val warmCpuKeys = LongLinkedOpenHashSet()
    private val coldBuilds = LongLinkedOpenHashSet()
    private var pendingCpuBytes = 0L
    private var warmCpuBytes = 0L
    private var selectionFrame = 0L

    private class EditBatch(val id: Long) {
        val minimumSources = HashMap<Long, Long>()
        val updates = HashMap<Long, Pair<HwSectionUpdate, SectionBuildPacket>>()
    }

    private fun discardEditBatch(key: Long) {
        val batch = editBatches[key] ?: return
        for (member in batch.minimumSources.keys) editBatches.remove(member)
        buildScheduler.releaseBuilds(batch.minimumSources.keys)
    }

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
            val own = SectionPos.asLong(pos)
            val keys = affected.filter { key ->
                cachedSections[key]?.let { key == own || it.triangleCount > 0 } == true
            }
            if (keys.isEmpty()) return
            val merged = EditBatch(++nextEditBatch)
            for (key in keys) {
                val previous = editBatches[key] ?: continue
                merged.minimumSources.putAll(previous.minimumSources)
                merged.updates.putAll(previous.updates)
            }
            for (key in keys) {
                for (member in buildScheduler.pendingBatchKeys(key)) {
                    val current = cachedSections[member] ?: continue
                    val packet = buildScheduler.getPendingBuild(member) ?: continue
                    if (member !in merged.minimumSources) {
                        merged.minimumSources[member] = current.sourceRevision
                        merged.updates[member] = current to packet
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

    val sceneRevision: Long get() = revision

    internal fun forEachSectionNeeAtTriangles(consume: (sectionX: Int, sectionY: Int, sectionZ: Int, words: IntArray) -> Unit) {
        synchronized(publicationLock) {
            val iter = emissiveSections.long2ObjectEntrySet().fastIterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val triangles = entry.value.neeAtTriangles
                if (triangles.isEmpty()) continue
                val key = entry.longKey
                consume(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), triangles)
            }
        }
    }

    fun consumeInvalidate(): Boolean {
        if (!invalidate) return false
        invalidate = false
        return true
    }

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
                if (prepared != null && prepared.first.sourceRevision < sourceRevision) batch.updates.remove(sectionKey)
            }
            pendingCaptures.add(sectionKey)
        }
    }

    internal fun capture(sectionPos: SectionPos, capture: SectionCapture) {
        val key = sectionPos.asLong()
        if (capture.epoch != GeometryStore.epoch()) return
        val fallbackSignature = packedTrianglesSignature(capture.fallback)
        val alreadyCurrent = synchronized(publicationLock) {
            if (!withinPublicationRange(sectionPos.x(), sectionPos.z())) return@synchronized true
            val sourceRevision = capture.canonical.sourceRevision
            if (sourceRevision != Long.MIN_VALUE && latestCaptureStarts[key]?.let { it > sourceRevision } == true) {
                return@synchronized true
            }
            val observed = cachedSections[key] ?: return@synchronized false
            if (sourceRevision != Long.MIN_VALUE && observed.sourceRevision >= sourceRevision) {
                return@synchronized true
            }
            val identical = key !in editBatches && (key !in coldBuilds || pendingCpuBytes >= pendingCpuLimit) &&
                observed.epoch == capture.epoch &&
                observed.fallbackSignature == fallbackSignature &&
                observed.connectivity == capture.connectivity &&
                (observed.triangleCount == 0 || observed.mediumCells.contentEquals(capture.mediumCells))
            if (identical) {
                observed.sourceRevision = maxOf(observed.sourceRevision, capture.canonical.sourceRevision)
                observed.needsRebuild = false
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
            }
            identical
        }
        if (alreadyCurrent) {
            val debug = debugCapture
            if (debug != null && debug.key == key && debug.signature == fallbackSignature && debug.vertices == null) {
                publishDebugVertices(debug, capture.epoch, packHwSectionAccel(capture.fallback).vertices)
            }
            return
        }

        val captureRevision = nextRevision.incrementAndGet()
        val accel = packHwSectionAccel(capture.fallback).let {
            if (capture.mediumCells == null || it.triangleCount == 0) it else it.copy(mediumCells = capture.mediumCells)
        }
        val debug = debugCapture
        if (debug != null && debug.key == key && debug.signature == fallbackSignature && debug.vertices == null) {
            publishDebugVertices(debug, capture.epoch, accel.vertices)
        }
        val update = HwSectionUpdate(
            capture.epoch,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            capture.connectivity, fallbackSignature,
            accel,
            capture.canonical.sourceRevision, captureRevision,
        )
        val buildRevision = nextRevision.incrementAndGet()
        val packet = prepareSectionPacket(update, accel, buildRevision)

        val published = synchronized(publicationLock) {
            if (!withinPublicationRange(update.x, update.z)) return@synchronized false
            if (update.epoch != GeometryStore.epoch()) return@synchronized false
            if (update.sourceRevision != Long.MIN_VALUE &&
                latestCaptureStarts[key]?.let { it > update.sourceRevision } == true
            ) return@synchronized false
            val batch = editBatches[key]
            if (batch != null) {
                if (update.sourceRevision <= batch.minimumSources.getValue(key)) return@synchronized false
                batch.updates[key] = update to packet
                if (batch.updates.size != batch.minimumSources.size) return@synchronized false
                return@synchronized GeometryStore.withCurrentEpoch(capture.epoch) {
                    if (batch.updates.values.any { it.first.epoch != capture.epoch }) return@withCurrentEpoch false
                    for ((sectionKey, prepared) in batch.updates) {
                        val (replacement, replacementPacket) = prepared
                        cachedSections.put(sectionKey, replacement)
                        if (replacement.neeAtTriangles.isNotEmpty()) {
                            val prev = emissiveSections.put(sectionKey, replacement)
                            if (prev !== replacement) emissiveRevision++
                        } else {
                            if (emissiveSections.remove(sectionKey) != null) emissiveRevision++
                        }
                        sectionColumns.add(sectionKey)
                        connectivityIndex.put(sectionKey, replacement.connectivity)
                        reachability.onSectionPublished(sectionKey)
                        val batchedPacket = replacementPacket.copy(
                            publicationBatch = batch.id, publicationBatchSize = batch.updates.size,
                            revision = nextRevision.incrementAndGet(),
                        )
                        publishCpuBuild(batchedPacket)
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
                    if (current != null) update.nextRayCaptureFrame = current.nextRayCaptureFrame
                    connectivityIndex.put(key, update.connectivity)
                    reachability.onSectionPublished(key)
                    changed = true
                    update
                }
                changed
            } ?: false
            if (accepted) {
                if (update.neeAtTriangles.isNotEmpty()) {
                    val prev = emissiveSections.put(key, update)
                    if (prev !== update) emissiveRevision++
                } else {
                    if (emissiveSections.remove(key) != null) emissiveRevision++
                }
                sectionColumns.add(key)
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
                publishCpuBuild(packet)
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
                removeCpuBuild(key)
                coldBuilds.remove(key)
                if (emissiveSections.remove(key) != null) emissiveRevision++
                latestCaptureStarts.remove(key)
                pendingCaptures.remove(key)
                queuedRecaptures.remove(key)
            }
            for (i in 0 until evictAffectedScratch.size) {
                val key = evictAffectedScratch.getLong(i)
                discardEditBatch(key)
                retainPendingBatchMembers(key)
                buildScheduler.offerRetire(key)
            }
            if (!evictAffectedScratch.isEmpty) {
                revision++
            }
        }
    }

    private fun retainPendingBatchMembers(evictedKey: Long) {
        val retained = buildScheduler.pendingBatchKeys(evictedKey).mapNotNull { key ->
            if (cachedSections.containsKey(key)) buildScheduler.getPendingBuild(key) else null
        }
        if (retained.isEmpty()) return
        val batch = ++nextEditBatch
        for (packet in retained) {
            publishCpuBuild(packet.copy(revision = nextRevision.incrementAndGet(),
                publicationBatch = batch, publicationBatchSize = retained.size))
        }
    }

    fun onLevelChange(newLevel: net.minecraft.client.multiplayer.ClientLevel?) {
        synchronized(publicationLock) {
            clearSceneState()
            level = newLevel
        }
    }

    private fun clearSceneState(): Boolean = synchronized(publicationLock) {
        val hadWorld = level != null || cachedSections.isNotEmpty()
        debugCapture = null
        level = null
        cameraSection = Long.MIN_VALUE
        cachedSections.clear()
        if (emissiveSections.isNotEmpty()) {
            emissiveSections.clear()
            emissiveRevision++
        }
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        pendingEnteringColumns.clear()
        buildScheduler.clear()
        clearCpuBuilds()
        invalidate = true
        revision++
        hadWorld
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
        maintainCpuBuilds(cameraX, cameraZ, radius, reachable)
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

    fun invalidateGeometryEpoch() = synchronized(publicationLock) {
        debugCapture = null
        cachedSections.clear()
        if (emissiveSections.isNotEmpty()) {
            emissiveSections.clear()
            emissiveRevision++
        }
        sectionColumns.clear()
        editBatches.clear()
        latestCaptureStarts.clear()
        pendingCaptures.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        clearReachabilityState()
        buildScheduler.clear()
        clearCpuBuilds()
        invalidate = true
        revision++
        Unit
    }

    fun releaseCpuAfterAccel(accelerated: Collection<SectionAccelBuild>) = synchronized(publicationLock) {
        buildScheduler.acknowledgeBuilds(accelerated)
        for (built in accelerated) {
            val packet = cpuBuilds[built.key] ?: continue
            if (packet.epoch != built.epoch || packet.revision != built.revision) continue
            removeCpuBuild(built.key)
            val bytes = packet.cost.stagingBytes
            if (bytes == 0L || bytes > warmCpuLimit) continue
            while (warmCpuBytes + bytes > warmCpuLimit) removeCpuBuild(warmCpuKeys.firstLong())
            cpuBuilds[built.key] = packet
            warmCpuKeys.add(built.key)
            warmCpuBytes += bytes
        }
    }

    fun requestRecapture(culledKeys: Collection<Long>) = synchronized(publicationLock) {
        buildScheduler.acknowledgeRetires(culledKeys)
        for (key in culledKeys) {
            if (buildScheduler.getPendingBuild(key) != null) continue
            val update = cachedSections[key] ?: continue
            if (update.triangleCount == 0) continue
            val packet = cpuBuilds[key]
            if (packet == null) coldBuilds.add(key)
            else publishCpuBuild(packet.copy(
                revision = nextRevision.incrementAndGet(), publicationBatch = 0L, publicationBatchSize = 1,
            ))
        }
    }

    private fun publishCpuBuild(packet: SectionBuildPacket) {
        val key = packet.key
        val previous = removeCpuBuild(key)
        val bytes = packet.cost.stagingBytes
        if (bytes > 0 && packet.publicationBatch == 0L && pendingCpuBytes + bytes > pendingCpuLimit) {
            previous?.let(buildScheduler::cancelBuild)
            coldBuilds.add(key)
            return
        }
        coldBuilds.remove(key)
        cpuBuilds[key] = packet
        pendingCpuKeys.add(key)
        pendingCpuBytes += bytes
        buildScheduler.offerBuild(packet)
    }

    private fun removeCpuBuild(key: Long): SectionBuildPacket? {
        val packet = cpuBuilds.remove(key) ?: return null
        if (warmCpuKeys.remove(key)) warmCpuBytes -= packet.cost.stagingBytes
        if (pendingCpuKeys.remove(key)) pendingCpuBytes -= packet.cost.stagingBytes
        return packet
    }

    private fun clearCpuBuilds() {
        cpuBuilds.clear()
        pendingCpuKeys.clear()
        warmCpuKeys.clear()
        coldBuilds.clear()
        pendingCpuBytes = 0
        warmCpuBytes = 0
        selectionFrame = 0
    }

    internal fun maintainCpuBuilds(cameraX: Int, cameraZ: Int, radius: Int, reachable: Set<Long>?) {
        selectionFrame++
        val refillThreshold = pendingCpuLimit * 3 / 4
        if (!coldBuilds.isEmpty() && pendingCpuBytes > pendingCpuLimit / 2) {
            for (check in 0 until minOf(pendingCpuKeys.size, CPU_BUILD_CHECKS_PER_FRAME)) {
                val key = pendingCpuKeys.removeFirstLong()
                pendingCpuKeys.add(key)
                val packet = checkNotNull(cpuBuilds[key])
                if (packet.publicationBatch == 0L && packet.cost.stagingBytes > 0 &&
                    key !in editBatches && shouldCullSection(key, cameraX, cameraZ, radius, reachable)) {
                    buildScheduler.cancelBuild(packet)
                    removeCpuBuild(key)
                    coldBuilds.add(key)
                }
            }
        }
        if (pendingCpuBytes > refillThreshold) return
        repeat(minOf(coldBuilds.size, CPU_BUILD_CHECKS_PER_FRAME)) {
            val key = coldBuilds.removeFirstLong()
            coldBuilds.add(key)
            if (shouldCullSection(key, cameraX, cameraZ, radius, reachable)) return@repeat
            val update = cachedSections.getValue(key)
            if (update.nextRayCaptureFrame <= selectionFrame && key !in queuedRecaptures && key !in editBatches) {
                update.nextRayCaptureFrame = selectionFrame + CPU_RECAPTURE_RETRY_FRAMES
                queueRecapture(key)
                return
            }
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

    override fun close() { clearSceneState() }

    private fun keepRadius(): Int = LuminaConfig.accelSectionRadius
    private fun cacheRadius(): Int = keepRadius() + 4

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
            connectivity = FULL_FACE_CONNECTIVITY,
            fallbackSignature = PackedTrianglesSignature(0, 0, 0),
            accel = SectionAccelArrays.EMPTY,
            sourceRevision = Long.MIN_VALUE,
            revision = captureRevision,
        )
        synchronized(publicationLock) {
            if (cachedSections.putIfAbsent(key, update) == null) {
                if (emissiveSections.remove(key) != null) emissiveRevision++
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
        if (cachedSections.containsKey(key)) return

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

    internal fun debugVertices(key: Long, signature: PackedTrianglesSignature): FloatArray? = synchronized(publicationLock) {
        val current = debugCapture
        if (current != null && current.key == key && current.signature == signature) {
            return@synchronized current.vertices
        }
        val requested = DebugCapture(key, signature)
        debugCapture = requested
        val packet = cpuBuilds[key]
        if (packet?.terrainSignature == signature) {
            requested.vertices = packet.prepared.vertices
        } else {
            queueRecapture(key)
        }
        requested.vertices
    }

    internal fun clearDebugVertices() {
        if (debugCapture != null) synchronized(publicationLock) { debugCapture = null }
    }

    private fun publishDebugVertices(capture: DebugCapture, epoch: Long, vertices: FloatArray) {
        synchronized(publicationLock) {
            if (debugCapture === capture && GeometryStore.epoch() == epoch) capture.vertices = vertices
        }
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
            if (synchronized(publicationLock) {
                    val debug = debugCapture
                    val needsDebug = debug != null && debug.key == key && debug.vertices == null
                    cachedSections[key]?.needsRebuild == false && key !in coldBuilds && !needsDebug
                }) continue
            if (level.isOutsideBuildHeight(SectionPos.sectionToBlockCoord(y)) || y < level.minSectionY || y >= level.maxSectionY) continue
            if (!level.chunkSource.hasChunk(x, z)) continue
            level.setSectionRangeDirty(x, y, z, x, y, z)
            submitted++
        }
    }

    private fun prepareSectionPacket(
        update: HwSectionUpdate,
        accel: SectionAccelArrays,
        revision: Int,
    ): SectionBuildPacket {
        val sectionX = update.x
        val sectionY = update.y
        val sectionZ = update.z
        val epoch = update.epoch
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
            revision = revision,
            sizing = BlasSizing.EMPTY,
            cost = AccelerationBuildCost.EMPTY,
            debugBounds = emptyBounds,
        )
        val prepared = prepareBlas(accel)
        if (prepared.triangleCount == 0) return emptyPacket()

        val opacity = OpacityMicromapData.bake(prepared, accel,
            me.snowmii.lumina.engine.material.AtlasAlphaMask.current)
        val sizing = BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount, opacity = opacity)
        val cost = BlasSizer.computeCost(
            prepared, accel.attrs.size + (accel.mediumCells?.size ?: 0), sizing, opacity = opacity,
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
            revision = revision,
            sizing = sizing,
            cost = cost,
            opacity = opacity,
            debugBounds = computeSectionDebugBounds(
                sectionX, sectionY, sectionZ, prepared.triangleCount, prepared.vertices,
            ),
            terrainSignature = update.fallbackSignature,
        )
    }

    private class HwSectionUpdate(
        val epoch: Long,
        val x: Int,
        val y: Int,
        val z: Int,
        @Volatile var connectivity: Long,
        val fallbackSignature: PackedTrianglesSignature,
        accel: SectionAccelArrays,
        var sourceRevision: Long,
        val revision: Int,
    ) {
        val triangleCount = accel.triangleCount
        val mediumCells = accel.mediumCells
        @Volatile var needsRebuild = false
        var nextRayCaptureFrame = 0L
        val neeAtTriangles = me.snowmii.lumina.engine.gi.sectionNeeAtTriangles(accel)
    }

    private companion object {
        const val CPU_BUILD_CHECKS_PER_FRAME = 64
        const val CPU_RECAPTURE_RETRY_FRAMES = 120L
    }
}

internal data class PackedTrianglesSignature(val count: Int, val dataHash: Int, val metaHash: Int)

internal fun packedTrianglesSignature(triangles: PackedTriangles): PackedTrianglesSignature {
    var dataHash = 1
    var metaHash = 1
    for (i in 0 until triangles.count * PackedTriangles.FLOATS_PER_TRI) {
        dataHash = 31 * dataHash + triangles.posUvLight[i].toBits()
    }
    for (i in 0 until triangles.count) metaHash = 31 * metaHash + triangles.meta[i]
    return PackedTrianglesSignature(triangles.count, dataHash, metaHash)
}

internal fun emitterCell(v: FloatArray, b: Int): Int {
    val e1x = v[b + 3] - v[b]; val e1y = v[b + 4] - v[b + 1]; val e1z = v[b + 5] - v[b + 2]
    val e2x = v[b + 6] - v[b]; val e2y = v[b + 7] - v[b + 1]; val e2z = v[b + 8] - v[b + 2]
    val nx = e1y * e2z - e1z * e2y; val ny = e1z * e2x - e1x * e2z; val nz = e1x * e2y - e1y * e2x
    val length = sqrt(nx * nx + ny * ny + nz * nz)
    if (!(length > 1.0e-6f)) return -1
    val cx = floor((v[b] + v[b + 3] + v[b + 6]) / 3f - nx / length * 0.01f).toInt()
    val cy = floor((v[b + 1] + v[b + 4] + v[b + 7]) / 3f - ny / length * 0.01f).toInt()
    val cz = floor((v[b + 2] + v[b + 5] + v[b + 8]) / 3f - nz / length * 0.01f).toInt()
    if (cx !in 0..15 || cy !in 0..15 || cz !in 0..15) return -1
    return cx + cy * 16 + cz * 256
}

private const val FULL_BLOCK_AREA = 6f
internal const val MAX_EMITTER_BOOST = 16f

internal fun compensateSmallEmitters(vertices: FloatArray, attrs: IntArray, triangleCount: Int) {
    var bounds: FloatArray? = null
    var partial: java.util.BitSet? = null
    val cells = IntArray(triangleCount) { -1 }
    for (t in 0..<triangleCount) {
        val emission = Float.fromBits(attrs[t * TriangleRecord.UINTS + 7])
        if (!(emission > 0f)) continue
        val b = t * 9
        val cell = emitterCell(vertices, b)
        if (cell < 0) continue
        cells[t] = cell
        val box = bounds ?: FloatArray(4096 * 6) { if (it % 6 < 3) Float.POSITIVE_INFINITY else Float.NEGATIVE_INFINITY }
            .also { bounds = it }
        val flags = partial ?: java.util.BitSet(4096).also { partial = it }
        var onBoundary = false
        for (axis in 0..2) {
            val a = vertices[b + axis]
            if (vertices[b + 3 + axis] == a && vertices[b + 6 + axis] == a && abs(a - a.roundToInt()) < 1.0e-3f) onBoundary = true
        }
        if (!onBoundary) flags.set(cell)
        for (vertex in 0..2) for (axis in 0..2) {
            val value = vertices[b + vertex * 3 + axis]
            box[cell * 6 + axis] = minOf(box[cell * 6 + axis], value)
            box[cell * 6 + 3 + axis] = maxOf(box[cell * 6 + 3 + axis], value)
        }
    }
    val flags = partial ?: return
    val box = checkNotNull(bounds)
    for (t in 0..<triangleCount) {
        val cell = cells[t]
        if (cell < 0 || !flags[cell]) continue
        val w = box[cell * 6 + 3] - box[cell * 6]
        val h = box[cell * 6 + 4] - box[cell * 6 + 1]
        val d = box[cell * 6 + 5] - box[cell * 6 + 2]
        val area = 2f * (w * h + h * d + w * d)
        val boost = (FULL_BLOCK_AREA / maxOf(area, 1.0e-3f)).coerceIn(1f, MAX_EMITTER_BOOST)
        val index = t * TriangleRecord.UINTS + 7
        attrs[index] = (Float.fromBits(attrs[index]) * boost).toRawBits()
    }
}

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
            thin = PackedTriangles.thin(meta),
        )
        TriangleRecord.writeTangent(attrs, out * TriangleRecord.UINTS, d, base)
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

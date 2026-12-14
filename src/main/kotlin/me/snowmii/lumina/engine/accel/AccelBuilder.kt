package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.debug.AccelCaptureStats
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.features.FeatureBlases
import me.snowmii.lumina.engine.accel.features.FeatureCapture
import me.snowmii.lumina.engine.accel.features.FeatureInstance
import me.snowmii.lumina.engine.accel.features.FeatureScene
import me.snowmii.lumina.engine.accel.terrain.ProxyAabbBlas
import me.snowmii.lumina.engine.accel.terrain.ProxyRequestReadback
import me.snowmii.lumina.engine.accel.terrain.SectionBuildPacket
import me.snowmii.lumina.engine.accel.terrain.TerrainBlases
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

/**
 * Publishes one TLAS per frame. Each update compacts finished BLASes, builds the sections and features that
 * changed in one batch, writes the TLAS over everything and commits it for the tracer to bind.
 */
internal class AccelBuilder(
    private val context: VulkanContext,
    beforeTlasMetadataAllocation: (() -> Unit)? = null,
) : AutoCloseable {
    private val resources = AccelResources(context)
    private val terrainBlases = TerrainBlases(resources)
    private val featureBlases = FeatureBlases(resources)
    private val tlasRing = TlasRing(resources)
    private val tlasWriter = TlasWriter(resources, beforeTlasMetadataAllocation)
    private val proxyRequests = ProxyRequestReadback(context)
    private var proxyBlas: ProxyAabbBlas? = null
    private var lastBlasBatch: CompletionToken? = null
    private var publicationPending = false
    private var featureTextureRevision = 0L
    private var publishedFeatureTextureRevision = 0L
    private var requestedSelfMode = SelfMode.LIGHTING_ONLY
    var visualRevision = 0L
        private set
    var committed: TlasSlot? = null
        private set

    fun beginFrame(sections: TerrainSections) {
        resources.reclaimCompleted()
        sections.refreshLandedFrontier()
    }

    fun readRequests(sections: TerrainSections) {
        proxyRequests.poll(onFrame = sections::beginRayVisibilityReadback, onHit = sections::requestHit)
    }

    /** Commits the active terrain around [anchor], including an empty TLAS when a loaded area has no geometry. */
    fun update(
        sections: TerrainSections,
        anchor: StationaryWorldAnchor,
        camera: Vec3,
        features: FeatureScene? = null,
        capture: FeatureCapture? = null,
        worldFeaturesVisible: Boolean = true,
        selfMode: SelfMode = SelfMode.LIGHTING_ONLY,
    ): Boolean {
        val previous = committed
        requestedSelfMode = selfMode
        val retryingPublication = publicationPending
        val ready = if (lastBlasBatch?.let(context::isComplete) == false) emptyList()
            else sections.readySections(camera)
        val origin = SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ)
        if (features != null) try {
            if (capture != null) features.update(capture, origin, selfMode != SelfMode.HIDDEN, worldFeaturesVisible, sections)
        } finally {
            featureTextureRevision = features.textureRevision
        }
        val compactionReady = terrainBlases.compactionReady
        val featureChanges = features != null && featureBlases.hasChanges(features, origin)
        if (!publicationPending && featureTextureRevision == publishedFeatureTextureRevision &&
            ready.isEmpty() && !compactionReady && sections.changed.isEmpty &&
            previous?.origin == origin && previous.worldFeaturesVisible == worldFeaturesVisible &&
            previous.selfMode == selfMode && !featureChanges) {
            recordFrameAccelStats(sections, features, previous.features)
            return true
        }
        try {
            val featureCapacity =
                if (features == null) 0 else featureBlases.instanceCapacity(features)
            if (!sections.hasLoadedColumns && sections.instanceCount == 0 && ready.isEmpty() &&
                previous == null && (features == null || features.isEmpty)) {
                dropCommitted(sections)
                return false
            }
            val packets = ready.map { section -> section to requireNotNull(section.ready) }
            val capacity = sections.instanceCount + packets.count { (section, packet) -> section.slot < 0 && !packet.empty } +
                featureCapacity
            val slot = tlasRing.acquire(Mth.smallestEncompassingPowerOfTwo(maxOf(1, capacity)), origin, committed)
            val commandBuffer = context.allocateRecordingCommandBuffer()
            publicationPending = true
            var built = false
            var updateSource: TlasSlot? = null
            var tail = previous?.features ?: emptyList()
            val recorded = runCatching {
                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL).use {
                    val proxy = proxyBlas ?: ProxyAabbBlas.record(context, commandBuffer).also { proxyBlas = it }
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS).use {
                        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_COMPACT).use {
                            terrainBlases.compact(commandBuffer, sections)
                        }
                        built = buildBlases(commandBuffer, sections, packets, features.takeIf { featureChanges }, origin)
                        if (features != null) tail = featureBlases.instances(origin, worldFeaturesVisible, selfMode,
                            proxy.address)
                    }
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TLAS).use {
                        val canUpdateTlas = ready.isEmpty() && !compactionReady &&
                            sections.changed.isEmpty && previous != null && previous !== slot && !slot.needsFullInit &&
                            previous.origin == origin && slot.origin == origin &&
                            previous.terrainCount == sections.instanceCount && slot.terrainCount == sections.instanceCount &&
                            previous.features.size == tail.size
                        if (canUpdateTlas) updateSource = previous
                        tlasRing.markChanged(sections.changed)
                        tlasWriter.write(commandBuffer, sections, anchor, proxy.address, slot, tail,
                            updateSource?.tlas?.handle() ?: VK10.VK_NULL_HANDLE)
                    }
                }
            }
            val submitted = context.enqueueOnEngineEncoder(commandBuffer)
            resources.seal(submitted)
            slot.markUsed(submitted)
            updateSource?.markUsed(submitted)
            featureBlases.markSubmitted(submitted)
            terrainBlases.markSubmitted(submitted)
            if (built) lastBlasBatch = submitted
            if (recorded.isFailure) {
                slot.needsFullInit = true
                slot.features = emptyList()
                featureBlases.discardBuckets()
            }
            recorded.getOrThrow()
            slot.features = tail
            slot.worldFeaturesVisible = worldFeaturesVisible
            slot.selfMode = selfMode
            commit(sections, slot, origin, submitted, retryingPublication)
            recordFrameAccelStats(sections, features, slot.features)
            return true
        } finally {
            resources.frame.reset()
        }
    }

    /** Returns whether any section BLAS was built; feature-only batches do not hold back the next sections. */
    private fun buildBlases(commandBuffer: VkCommandBuffer, sections: TerrainSections,
        ready: List<Pair<TerrainSections.Section, SectionBuildPacket>>, features: FeatureScene?, origin: Long): Boolean {
        val batch = BlasBatch()
        var exhausted = false
        val terrain = LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_UPLOAD).use {
            if (features != null) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_FEATURES).use {
                exhausted = featureBlases.sync(commandBuffer, features, origin, batch, committed?.features,
                    sections.featureLightArena)
            }
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_LAND).use {
                terrainBlases.prepare(commandBuffer, sections, ready, batch)
            }
        }
        if (!exhausted && !terrain.exhausted) resources.relievePressure()
        if (batch.isEmpty) return false
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_RECORD).use {
            batch.record(commandBuffer, resources.buildStack)
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_LAND).use {
            terrainBlases.land(commandBuffer, sections, terrain)
        }
        return terrain.builds.isNotEmpty()
    }

    private fun recordFrameAccelStats(sections: TerrainSections, features: FeatureScene?, tail: List<FeatureInstance>) {
        if (!LuminaFrameProfiler.isObserving()) {
            resources.frame.reset()
            return
        }
        val frame = resources.frame
        LuminaFrameProfiler.recordAccel(
            AccelCaptureStats(
                blases = frame.blases,
                stagedBytes = frame.stagedBytes,
                grownBytes = frame.grownBytes,
                tlasMetadataBytes = frame.tlasMetadataBytes,
                terrainBlases = frame.terrainBlases,
                featureBlases = frame.featureBlases,
                terrainInstances = sections.instanceCount,
                tlasInstances = committed?.count ?: (sections.instanceCount + tail.size),
                worldFeatureTris = featureBlases.stillTriangleCount + featureBlases.dynamicTriangleCount,
                posedFeatureTris = features?.posedTriangles ?: 0,
                viewerFeatureTris = featureBlases.viewerTriangleCount,
                textureUsed = HardwarePathTracer.textureUsed(),
                textureCapacity = HardwarePathTracer.textureCapacity(),
            )
        )
        frame.reset()
    }

    fun memorySummary(): String = "${resources.poolSummary()}, ${terrainBlases.summary()}"

    fun bindings(anchor: StationaryWorldAnchor): TerrainAccel.Bindings? {
        val slot = committed ?: return null
        if (slot.selfMode != requestedSelfMode) return null
        if (slot.features.isNotEmpty() && featureTextureRevision != publishedFeatureTextureRevision) return null
        return TerrainAccel.Bindings(context, slot.tlas.handle(), slot.geometryTable.handle(), 0L,
            slot.geometryTable.size(), anchor.version, slot, proxyRequests.acquire(slot.terrainCount, slot.sceneRevision))
    }

    fun invalidate(sections: TerrainSections) {
        dropCommitted(sections)
        proxyRequests.invalidate()
        featureBlases.forgetShapes()
    }

    fun reportPressure(failure: Throwable) = resources.reportPressure(failure)

    private fun commit(sections: TerrainSections, slot: TlasSlot, origin: Long, token: CompletionToken,
                       retryingPublication: Boolean) {
        val previous = committed
        if (retryingPublication || previous?.sceneRevision != sections.sceneRevision || resources.frame.featureBlases > 0 ||
            previous.features.size != slot.features.size || previous.worldFeaturesVisible != slot.worldFeaturesVisible ||
            previous.selfMode != slot.selfMode) {
            visualRevision++
        }
        sections.changed.clear()
        slot.origin = origin
        slot.sceneRevision = sections.sceneRevision
        slot.needsFullInit = false
        slot.dirtySlots.clear()
        committed = slot
        publishedFeatureTextureRevision = featureTextureRevision
        publicationPending = false
        retire(sections, token)
    }

    private fun dropCommitted(sections: TerrainSections) {
        val token = context.lastSubmittedToken()
        committed = null
        publicationPending = false
        tlasRing.invalidateAll()
        retire(sections, token)
        sections.changed.clear()
    }

    private fun retire(sections: TerrainSections, token: CompletionToken) {
        for (blas in sections.retired) context.retire(token) { blas.close() }
        sections.retired.clear()
        featureBlases.retire(token)
    }

    override fun close() {
        terrainBlases.close()
        proxyRequests.close()
        proxyBlas?.close()
        proxyBlas = null
        committed = null
        tlasRing.close()
        featureBlases.close()
        resources.close()
    }
}

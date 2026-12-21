package me.snowmii.lumina.scene

import me.snowmii.lumina.debug.AccelCaptureStats
import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.scene.features.DynamicBlasSlot
import me.snowmii.lumina.scene.features.FeatureBlases
import me.snowmii.lumina.scene.features.FeatureCapture
import me.snowmii.lumina.scene.features.FeatureScene
import me.snowmii.lumina.scene.terrain.ProxyAabbBlas
import me.snowmii.lumina.scene.terrain.ProxyRequestReadback
import me.snowmii.lumina.scene.terrain.TerrainBlases
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.memoryBarrier
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkCommandBuffer

internal class AccelBuilder(private val context: VulkanContext) : AutoCloseable {
    internal val resources = AccelResources(context)
    private val terrainBlases = TerrainBlases(resources)
    private val featureBlases = FeatureBlases(resources)
    private val tlasRing = TlasRing(resources)
    private val tlasWriter = TlasWriter(resources)
    private val proxyRequests = ProxyRequestReadback(context)
    private var proxyBlas: ProxyAabbBlas? = null
    private var publicationPending = false
    private var asyncVisibilityPending = false
    private var requested: PublishedKey? = null
    private var featuresPlaced = false
    var visualRevision = 0L
        private set
    private var committed: TlasSlot? = null
    private var committedDynamic: DynamicBlasSlot? = null
    private var committedViewer: DynamicBlasSlot? = null

    fun readRequests(sections: TerrainSections) {
        proxyRequests.poll(onFrame = sections::beginRayVisibilityReadback, onHit = sections::requestHit)
    }

    fun update(
        sections: TerrainSections,
        anchor: StationaryWorldAnchor,
        camera: Vec3,
        features: FeatureScene? = null,
        capture: FeatureCapture? = null,
        worldFeaturesVisible: Boolean = true,
        textureUsed: Int = 0,
        textureCapacity: Int = 0,
    ): Boolean {
        try {
            val previous = committed
            val retryingPublication = publicationPending
            resources.asyncArenas.reclaim(context.asyncCompute().pollCompleted())
            val wake: (Long) -> Unit = if (features != null) features::wakeSection else NO_OP_WAKE
            if (terrainBlases.poll(sections, wake)) asyncVisibilityPending = true
            val origin = SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ)
            val featureToken = features?.let { syncFeatures(it, capture, camera, origin, sections, previous) }
            terrainBlases.submit(sections, wake)
            val key = PublishedKey(origin, worldFeaturesVisible, LuminaConfig.selfMode, features?.textureRevision ?: 0L)
            requested = key
            val tlasDirty = retryingPublication || previous?.published != key ||
                !sections.changed.isEmpty || sections.layoutChanged || !featureBlases.changed.isEmpty || featureBlases.layoutChanged
            if (featureToken == null && !tlasDirty) {
                recordFrameAccelStats(sections, textureUsed, textureCapacity)
                return true
            }
            if (featureToken == null && !sections.hasLoadedColumns && sections.instanceCount == 0 &&
                previous == null && (features == null || features.isEmpty)
            ) {
                dropCommitted(sections)
                return false
            }
            publish(sections, anchor, features != null, key, previous, retryingPublication, tlasDirty, featureToken)
            recordFrameAccelStats(sections, textureUsed, textureCapacity)
            return true
        } finally {
            resources.frame.reset()
        }
    }

    private fun syncFeatures(
        features: FeatureScene, capture: FeatureCapture?, camera: Vec3, origin: Long,
        sections: TerrainSections, previous: TlasSlot?,
    ): CompletionToken? {
        if (!featuresPlaced) { features.invalidateAll(); featuresPlaced = true }
        val dynamicPlaced = featureBlases.dynamicSlot != null
        val viewerPlaced = featureBlases.viewerSlot != null
        val anchorMoved = previous?.published?.origin != origin
        if (!features.prepare(capture, camera, sections, dynamicPlaced, viewerPlaced) && !(anchorMoved && (dynamicPlaced || viewerPlaced))) {
            return null
        }
        val sync = FrameInstrumentation.cpu(FrameInstrumentation.Zone.ACCEL_BLAS).use {
            featureBlases.sync(features, capture, origin, sections)
        }
        if (!sync.exhausted) resources.relievePressure()
        return sync.token
    }

    private fun publish(
        sections: TerrainSections, anchor: StationaryWorldAnchor, featuresActive: Boolean, key: PublishedKey,
        previous: TlasSlot?, retryingPublication: Boolean, tlasDirty: Boolean, featureToken: CompletionToken?,
    ) {
        val commandBuffer = context.allocateRecordingCommandBuffer()
        publicationPending = true
        var write: TlasWrite? = null
        val recorded = runCatching {
            FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_ACCEL).use {
                val proxy = proxyBlas ?: ProxyAabbBlas.record(resources, commandBuffer).also { proxyBlas = it }
                if (asyncVisibilityPending) {
                    commandBuffer.memoryBarrier(
                        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                        AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or context.shaderStages,
                        0,
                        AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR or VK10.VK_ACCESS_SHADER_READ_BIT,
                    )
                    asyncVisibilityPending = false
                }
                if (tlasDirty) FrameInstrumentation.cpu(FrameInstrumentation.Zone.ACCEL_TLAS).use {
                    write = recordTlas(commandBuffer, sections, anchor, featuresActive, key, previous, proxy.address)
                }
            }
        }
        if (featureToken != null) {
            if (recorded.isSuccess) {
                val waitStages = KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT or
                    if (context.rayTracingPipelineEnabled) KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR else 0L
                context.waitOnEngineEncoder(featureBlases.computeSemaphore, featureToken.value, waitStages)
            } else {
                featureBlases.waitIdle()
            }
        }
        val submitted = context.enqueueOnEngineEncoder(commandBuffer)
        resources.seal(submitted)
        val written = write
        written?.slot?.markUsed(submitted)
        written?.updateSource?.markUsed(submitted)
        featureBlases.markSubmitted(submitted)
        if (recorded.isFailure) {
            dropCommitted(sections)
            featureBlases.clearAll()
            featuresPlaced = false
        }
        recorded.getOrThrow()
        if (written != null) {
            commit(sections, written.slot, key, submitted, retryingPublication)
        } else {
            publicationPending = false
            retire(sections, submitted)
        }
    }

    private class TlasWrite(val slot: TlasSlot, val updateSource: TlasSlot?)

    private fun recordTlas(
        commandBuffer: VkCommandBuffer, sections: TerrainSections, anchor: StationaryWorldAnchor, featuresActive: Boolean,
        key: PublishedKey, previous: TlasSlot?, proxyAddress: Long,
    ): TlasWrite {
        val activeFeatures = if (featuresActive) featureBlases else null
        val count = sections.instanceCount + (activeFeatures?.count ?: 0)
        val geomCount = tlasWriter.prepareGeometries(sections, activeFeatures)
        val target = tlasRing.acquire(
            Mth.smallestEncompassingPowerOfTwo(maxOf(1, count)),
            Mth.smallestEncompassingPowerOfTwo(maxOf(1, geomCount)),
            committed,
        )
        val prevKey = previous?.published
        val sameView = prevKey != null && prevKey.worldFeaturesVisible == key.worldFeaturesVisible && prevKey.selfMode == key.selfMode
        if (!sameView) tlasWriter.invalidateFeatures()
        val updateSource = previous?.takeIf {
            sameView && !sections.layoutChanged && (activeFeatures == null || !activeFeatures.layoutChanged) &&
                prevKey.origin == key.origin && it.count == count
        }
        tlasWriter.write(
            commandBuffer, sections, activeFeatures, anchor, proxyAddress, target,
            key.worldFeaturesVisible, key.selfMode, updateSource?.tlas?.handle() ?: VK10.VK_NULL_HANDLE,
        )
        return TlasWrite(target, updateSource)
    }

    private fun recordFrameAccelStats(sections: TerrainSections, textureUsed: Int, textureCapacity: Int) {
        if (!FrameInstrumentation.isObserving()) return
        val frame = resources.frame
        FrameInstrumentation.recordAccel(
            AccelCaptureStats(
                blases = frame.blases,
                stagedBytes = frame.stagedBytes,
                grownBytes = frame.grownBytes,
                tlasMetadataBytes = frame.tlasMetadataBytes,
                terrainBlases = frame.terrainBlases,
                featureBlases = frame.featureBlases,
                terrainInstances = sections.instanceCount,
                tlasInstances = committed?.count ?: sections.instanceCount,
                worldFeatureTris = featureBlases.worldTriangleCount,
                viewerFeatureTris = featureBlases.viewerTriangleCount,
                textureUsed = textureUsed,
                textureCapacity = textureCapacity,
            )
        )
    }

    fun memorySummary(): String = "${resources.poolSummary()}, ${terrainBlases.summary()}"

    fun bindings(anchor: StationaryWorldAnchor): TerrainAccel.Bindings? {
        val slot = committed ?: return null
        val want = requested ?: return null
        val have = slot.published ?: return null
        if (slot.featureCount > 0 && have.featureTextureRevision != want.featureTextureRevision) return null
        return TerrainAccel.Bindings(context, slot.tlas.handle(), slot.geometryTable.handle(),
            anchor.version, slot, committedDynamic, committedViewer,
            proxyRequests.acquire(slot.terrainCount, slot.sceneRevision))
    }

    fun invalidate(sections: TerrainSections) {
        dropCommitted(sections)
        proxyRequests.invalidate()
        featureBlases.clearAll()
        featuresPlaced = false
    }

    private fun commit(
        sections: TerrainSections, slot: TlasSlot, key: PublishedKey, token: CompletionToken, retryingPublication: Boolean,
    ) {
        val previous = committed
        val prevKey = previous?.published
        if (retryingPublication || previous?.sceneRevision != sections.sceneRevision || resources.frame.featureBlases > 0 ||
            !featureBlases.changed.isEmpty || featureBlases.layoutChanged ||
            prevKey?.worldFeaturesVisible != key.worldFeaturesVisible || prevKey.selfMode != key.selfMode
        ) {
            visualRevision++
        }
        sections.changed.clear()
        sections.layoutChanged = false
        featureBlases.clearChangeFlags()
        slot.published = key
        slot.sceneRevision = sections.sceneRevision
        committed = slot
        committedDynamic = featureBlases.dynamicSlot
        committedViewer = featureBlases.viewerSlot
        publicationPending = false
        retire(sections, token)
    }

    private fun dropCommitted(sections: TerrainSections) {
        val token = context.lastSubmittedToken()
        committed = null
        committedDynamic = null
        committedViewer = null
        publicationPending = false
        tlasWriter.invalidate()
        retire(sections, token)
        sections.changed.clear()
        sections.layoutChanged = false
        featureBlases.clearChangeFlags()
    }

    private fun retire(sections: TerrainSections, token: CompletionToken) {
        for (blas in sections.retired) {
            if (blas.compacting) blas.pendingRetireToken = token
            else context.retire(token) { blas.close() }
        }
        sections.retired.clear()
    }

    override fun close() {
        terrainBlases.close()
        proxyRequests.close()
        proxyBlas?.close()
        proxyBlas = null
        committed = null
        tlasWriter.close()
        tlasRing.close()
        featureBlases.close()
        resources.close()
    }

    private companion object {
        val NO_OP_WAKE: (Long) -> Unit = {}
    }
}

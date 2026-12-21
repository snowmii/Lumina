package me.snowmii.lumina.scene

import me.snowmii.lumina.scene.features.DynamicBlasSlot
import me.snowmii.lumina.scene.features.FeatureCapture
import me.snowmii.lumina.scene.features.FeatureScene
import me.snowmii.lumina.scene.terrain.ProxyRequestReadback
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import net.minecraft.core.SectionPos.SECTION_SIZE
import net.minecraft.world.phys.Vec3
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import kotlin.math.abs
import kotlin.math.floor

private val logger = LoggerFactory.getLogger("lumina-hwrt")

internal data class StationaryWorldAnchor(
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    val version: Long,
) {
    val blockX: Long get() = sectionX.toLong() * SECTION_SIZE
    val blockY: Long get() = sectionY.toLong() * SECTION_SIZE
    val blockZ: Long get() = sectionZ.toLong() * SECTION_SIZE

    fun select(cameraX: Double, cameraY: Double, cameraZ: Double, renderDistanceBlocks: Int): StationaryWorldAnchor {
        require(renderDistanceBlocks > 0)
        if (abs(cameraX - blockX) <= renderDistanceBlocks &&
            abs(cameraY - blockY) <= renderDistanceBlocks &&
            abs(cameraZ - blockZ) <= renderDistanceBlocks
        ) return this
        return at(cameraX, cameraY, cameraZ, Math.incrementExact(version))
    }

    companion object {
        fun at(cameraX: Double, cameraY: Double, cameraZ: Double, version: Long = 1L): StationaryWorldAnchor {
            require(cameraX.isFinite() && cameraY.isFinite() && cameraZ.isFinite() && version > 0L)
            return StationaryWorldAnchor(
                floor(cameraX / SECTION_SIZE).toInt(),
                floor(cameraY / SECTION_SIZE).toInt(),
                floor(cameraZ / SECTION_SIZE).toInt(),
                version,
            )
        }
    }
}

object TerrainAccel : AutoCloseable {
    class Bindings internal constructor(
        val context: VulkanContext,
        val tlasHandle: Long,
        val geometryTableHandle: Long,
        val anchorVersion: Long,
        private val slot: TlasSlot,
        private val dynamicSlot: DynamicBlasSlot?,
        private val viewerSlot: DynamicBlasSlot?,
        private val requests: ProxyRequestReadback.Lease,
    ) : AutoCloseable {
        val proxyRequestBufferHandle: Long get() = requests.bufferHandle
        val proxyRequestSizeBytes: Long get() = requests.sizeBytes
        val hasProxies: Boolean get() = slot.hasProxies
        fun clearProxyRequests(commandBuffer: VkCommandBuffer) = requests.clear(commandBuffer)
        fun recordProxyReadback(commandBuffer: VkCommandBuffer) = requests.recordReadback(commandBuffer)
        fun markSubmitted(token: CompletionToken) {
            slot.markUsed(token)
            dynamicSlot?.markUsed(token)
            viewerSlot?.markUsed(token)
            requests.markSubmitted(token)
        }
        override fun close() = requests.close()
    }

    private var context: VulkanContext? = null
    private var gpu: AccelBuilder? = null
    private var committedAnchor: StationaryWorldAnchor? = null
    var failure: String? = null
        private set

    fun install() {
        VulkanContext.onRegistered { registered -> closeGpu(); context = registered }
    }

    internal fun worldAnchor(): StationaryWorldAnchor? = committedAnchor
    fun maxMicromapLevel(): Int = gpu?.resources?.maxMicromapLevel ?: 0
    fun memorySummary(): String = gpu?.memorySummary() ?: "terrain not created"
    internal fun visualRevision(): Long = gpu?.visualRevision ?: 0L
    fun retry() { failure = null }

    fun beginFrame(): Boolean {
        if (!LuminaConfig.enabled || failure != null) return false
        val active = gpu ?: createGpu() ?: return false
        active.resources.reclaimCompleted()
        return true
    }

    internal fun readRequests(sections: TerrainSections) = requireNotNull(gpu).readRequests(sections)

    internal fun frame(
        sections: TerrainSections, camera: Vec3, renderDistanceBlocks: Int, features: FeatureScene? = null,
        capture: FeatureCapture? = null, worldFeaturesVisible: Boolean = true,
        textureUsed: Int = 0, textureCapacity: Int = 0,
    ) {
        val active = requireNotNull(gpu)
        val anchor = committedAnchor?.select(camera.x, camera.y, camera.z, renderDistanceBlocks)
            ?: StationaryWorldAnchor.at(camera.x, camera.y, camera.z)
        if (capture == null) features?.clear()
        try {
            committedAnchor = if (
                active.update(sections, anchor, camera, features, capture, worldFeaturesVisible, textureUsed, textureCapacity)
            ) anchor else null
        } catch (ex: RuntimeException) {
            if (generateSequence<Throwable>(ex) { it.cause }.any { it is GpuMemoryExhaustedException }) {
                active.resources.reportPressure(ex)
            } else {
                logger.warn("Terrain acceleration failed; disabling hardware rays for this session", ex)
                failure = ex.message ?: "terrain acceleration failed"
                committedAnchor = null
            }
        }
    }

    fun bindingsFor(candidate: VulkanContext): Bindings? =
        if (context !== candidate) null else gpu?.bindings(committedAnchor ?: return null)

    fun invalidate(sections: TerrainSections) {
        committedAnchor = null
        gpu?.invalidate(sections)
    }

    fun releaseWorld(sections: TerrainSections) {
        committedAnchor = null
        if (gpu == null) return
        waitForDeviceIdle()
        closeGpu()
        sections.retired.clear()
    }

    fun waitForDeviceIdle() {
        val active = context ?: return
        active.waitForDeviceIdle()
        active.completeAfterDeviceIdle()
    }

    override fun close() {
        committedAnchor = null
        if (gpu != null) waitForDeviceIdle()
        closeGpu()
    }

    private fun createGpu(): AccelBuilder? = context?.let { active ->
        runCatching { AccelBuilder(active) }.onSuccess { gpu = it }.getOrElse { ex ->
            logger.warn("Terrain acceleration init failed", ex)
            failure = ex.message ?: "terrain acceleration init failed"
            committedAnchor = null
            null
        }
    }

    private fun closeGpu() { gpu?.close(); gpu = null }
}

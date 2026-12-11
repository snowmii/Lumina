package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.features.FeatureCapture
import me.snowmii.lumina.engine.accel.features.FeatureScene
import me.snowmii.lumina.engine.accel.terrain.ProxyRequestReadback
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import net.minecraft.core.SectionPos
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
            require(cameraX.isFinite() && cameraY.isFinite() && cameraZ.isFinite())
            require(version > 0L)
            return StationaryWorldAnchor(
                floor(cameraX / SECTION_SIZE).toInt(),
                floor(cameraY / SECTION_SIZE).toInt(),
                floor(cameraZ / SECTION_SIZE).toInt(),
                version,
            )
        }
    }
}

/** Owns the GPU side of terrain: section BLASes, the TLAS ring and the ray-hit readback. Render thread only. */
object TerrainAccel : AutoCloseable {
    class Bindings internal constructor(
        val context: VulkanContext,
        val tlasHandle: Long,
        val geometryTableHandle: Long,
        val geometryTableOffset: Long,
        val geometryTableSize: Long,
        val anchorVersion: Long,
        private val slot: TlasSlot,
        private val requests: ProxyRequestReadback.Lease,
    ) : AutoCloseable {
        val proxyRequestBufferHandle: Long get() = requests.bufferHandle
        val proxyRequestSizeBytes: Long get() = requests.sizeBytes
        fun clearProxyRequests(commandBuffer: VkCommandBuffer) = requests.clear(commandBuffer)
        fun recordProxyReadback(commandBuffer: VkCommandBuffer) = requests.recordReadback(commandBuffer)
        fun markSubmitted(token: CompletionToken) {
            slot.markUsed(token)
            requests.markSubmitted(token)
        }
        override fun close() = requests.close()
    }

    private var context: VulkanContext? = null
    private var gpu: AccelBuilder? = null
    private var committedAnchor: StationaryWorldAnchor? = null

    /** Why terrain acceleration gave up; it stays off until [retry]. */
    var failure: String? = null
        private set

    init {
        VulkanContext.onRegistered { registered ->
            closeGpu()
            context = registered
        }
    }

    fun install() = Unit

    internal fun worldAnchor(): StationaryWorldAnchor? = committedAnchor

    fun memorySummary(): String = gpu?.memorySummary() ?: "terrain not created"

    internal fun visualRevision(): Long = gpu?.visualRevision ?: 0L

    fun beginFrame(sections: TerrainSections): Boolean {
        if (!LuminaConfig.enabled || failure != null) return false
        val active = gpu ?: createGpu() ?: return false
        active.beginFrame(sections)
        return true
    }

    internal fun readRequests(sections: TerrainSections) {
        requireNotNull(gpu).readRequests(sections)
    }

    internal fun frame(
        sections: TerrainSections, camera: Vec3, renderDistanceBlocks: Int, features: FeatureScene,
        capture: FeatureCapture?, selfMode: SelfMode, worldFeaturesVisible: Boolean = true,
    ) {
        val active = requireNotNull(gpu)
        val anchor = committedAnchor?.select(camera.x, camera.y, camera.z, renderDistanceBlocks)
            ?: StationaryWorldAnchor.at(camera.x, camera.y, camera.z)
        if (capture == null) features.clear(SectionPos.asLong(anchor.sectionX, anchor.sectionY, anchor.sectionZ))
        try {
            committedAnchor = if (active.update(sections, anchor, camera, features, capture,
                    worldFeaturesVisible, selfMode)) anchor else null
        } catch (failure: RuntimeException) {
            if (generateSequence<Throwable>(failure) { it.cause }.any { it is GpuMemoryExhaustedException }) {
                active.reportPressure(failure)
            } else {
                logger.warn("Terrain acceleration failed; disabling hardware rays for this session", failure)
                fail(failure, "terrain acceleration failed")
            }
        }
    }

    fun bindingsFor(candidate: VulkanContext): Bindings? {
        if (context !== candidate) return null
        return gpu?.bindings(committedAnchor ?: return null)
    }

    /** Forgets the committed TLAS after [sections] renumbered its slots (resource reload or level change). */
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

    private fun createGpu(): AccelBuilder? {
        val active = context ?: return null
        return runCatching { AccelBuilder(active) }.onSuccess { gpu = it }.getOrElse { failure ->
            logger.warn("Terrain acceleration init failed", failure)
            fail(failure, "terrain acceleration init failed")
            null
        }
    }

    fun retry() {
        failure = null
    }

    private fun fail(cause: Throwable, fallback: String) {
        failure = cause.message ?: fallback
        committedAnchor = null
    }

    private fun closeGpu() {
        gpu?.close()
        gpu = null
    }
}

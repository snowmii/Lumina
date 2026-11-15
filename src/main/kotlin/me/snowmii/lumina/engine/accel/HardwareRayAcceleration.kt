package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.anchor.StationaryWorldAnchor
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

object HardwareRayAcceleration : AutoCloseable {
    class Bindings internal constructor(
        val context: VulkanContext,
        val tlasHandle: Long,
        val geometryTableHandle: Long,
        val geometryTableOffset: Long,
        val geometryTableSize: Long,
        val anchorVersion: Long,
        val sceneEpoch: Long,
        private val pin: SceneAcceleration.SceneUse,
    ) : AutoCloseable {
        val proxyRequestBufferHandle: Long get() = pin.proxyRequestBufferHandle
        val proxyRequestSizeBytes: Long get() = pin.proxyRequestSizeBytes
        fun clearProxyRequests(commandBuffer: VkCommandBuffer) = pin.clearProxyRequests(commandBuffer)
        fun recordProxyReadback(commandBuffer: VkCommandBuffer) = pin.recordProxyReadback(commandBuffer)
        fun markSubmitted(token: GpuCompletionToken) = pin.markSubmitted(token)
        override fun close() = pin.close()
    }

    private val logger = LoggerFactory.getLogger("lumina-hwrt")
    private val accelerationLock = Any()
    private val invalidationEpoch = AtomicLong()
    private var context: VulkanContext? = null
    private var acceleration: SceneAcceleration? = null
    private var committedAnchor: StationaryWorldAnchor? = null
    private var lastPressureWarningNanos = 0L
    private var retireOnlySync = false

    internal fun worldAnchor(): StationaryWorldAnchor? = synchronized(accelerationLock) { committedAnchor }

    init {
        VulkanContext.onRegistered { registered ->
            synchronized(accelerationLock) {
                runCatching {
                    closeResources()
                    context = registered
                    invalidationEpoch.incrementAndGet()
                }.onFailure { error ->
                    runCatching { closeResources() }
                    logger.warn("Hardware acceleration init failed", error)
                }
            }
        }
    }

    fun install() = Unit

    fun beginFrame() = synchronized(accelerationLock) { acceleration?.beginFrame(); Unit }

    fun waitForDeviceIdle() = synchronized(accelerationLock) {
        context?.let {
            it.waitForDeviceIdle()
            it.completeAfterDeviceIdle()
        }
    }

    fun prepare(hwScene: HardwareRayScene, cameraX: Double, cameraY: Double, cameraZ: Double): Boolean {
        val lockWait = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_LOCK)
        return synchronized(accelerationLock) {
            lockWait.close()
            prepareLocked(hwScene, cameraX, cameraY, cameraZ)
        }
    }

    private fun prepareLocked(hwScene: HardwareRayScene, cameraX: Double, cameraY: Double, cameraZ: Double): Boolean {
        if (!HardwareRaySupport.available()) return false
        val activeContext = context ?: return false
        val active = ensureAcceleration(activeContext) ?: return false
        return hwScene.withStableUpdates {
            if (hwScene.consumeInvalidate()) {
                active.invalidateAll()
                committedAnchor = null
                invalidationEpoch.incrementAndGet()
            }
            hwScene.markRayRequested(active.pollRequestedSections())
            val nextAnchor = committedAnchor?.select(cameraX, cameraY, cameraZ)
                ?: StationaryWorldAnchor.at(cameraX, cameraY, cameraZ)
            val radius = LuminaConfig.accelSectionRadius
            val retires = hwScene.pendingRetires()
            val proxies = hwScene.pendingProxies()
            val builds = if (retireOnlySync) emptyList() else hwScene.pendingBuilds()
            if (!active.needsSync(nextAnchor.sectionX, nextAnchor.sectionY, nextAnchor.sectionZ, radius,
                    retires.isNotEmpty() || proxies.isNotEmpty() || builds.isNotEmpty())) {
                retireOnlySync = false
                return@withStableUpdates active.ready
            }
            runCatching {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_SYNC).use {
                    val commandBuffer = activeContext.allocateRecordingCommandBuffer()
                    val recorded = LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL).use {
                        active.sync(builds, retires, nextAnchor.sectionX, nextAnchor.sectionY, nextAnchor.sectionZ,
                            radius, commandBuffer, proxies)
                    }
                    val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
                    active.markTransactionEnqueued(token)
                    if (!recorded) {
                        active.abandonUploads()
                        return@use
                    }
                    val previousTlas = active.tlasHandle()
                    active.commitUploads()
                    retireOnlySync = false
                    if (active.takePersistentPressure()) hwScene.reportMemoryPressure()
                    hwScene.acknowledgeRetires(retires)
                    hwScene.acknowledgeProxies(active.takeRegisteredProxies())
                    hwScene.acknowledgeBuilds(active.takeRebuiltPackets())
                    if (active.tlasHandle() != previousTlas || committedAnchor != nextAnchor) {
                        invalidationEpoch.incrementAndGet()
                    }
                    committedAnchor = nextAnchor
                }
                active.ready
            }.onFailure { error ->
                active.abandonUploads()
                val oom = error.message?.contains("VkResult -2") == true ||
                    error.message?.contains("OUT_OF_DEVICE_MEMORY", ignoreCase = true) == true ||
                    error.message?.contains("arena exhausted", ignoreCase = true) == true ||
                    error.message?.contains("ring exhausted", ignoreCase = true) == true
                if (oom) {
                    retireOnlySync = true
                    hwScene.reportMemoryPressure()
                    val now = System.nanoTime()
                    if (now - lastPressureWarningNanos >= 1_000_000_000L) {
                        lastPressureWarningNanos = now
                        logger.warn("Hardware accel VRAM pressure (will retry): {}", error.message)
                    }
                } else {
                    logger.warn("Hardware accel sync failed; disabling HW rays for this session", error)
                    HardwareRaySupport.disableAfterFailure(error.message ?: "accel sync failed")
                }
            }.getOrElse { active.ready && HardwareRaySupport.available() }
        }
    }

    fun invalidateForResourceReload() = synchronized(accelerationLock) {
        acceleration?.prepareResourceReload()
        committedAnchor = null
        invalidationEpoch.incrementAndGet()
        Unit
    }

    fun reclaimReloadGeometry() = synchronized(accelerationLock) {
        acceleration?.reclaimReloadGeometry()
        Unit
    }

    fun invalidateForLevelChange(worldLeaving: Boolean) = synchronized(accelerationLock) {
        if (worldLeaving) {
            acceleration?.close()
            acceleration = null
        } else {
            acceleration?.invalidateAll()
        }
        committedAnchor = null
        invalidationEpoch.incrementAndGet()
        Unit
    }

    private fun ensureAcceleration(activeContext: VulkanContext): SceneAcceleration? =
        acceleration ?: runCatching {
            SceneAcceleration(activeContext).also { acceleration = it }
        }.getOrElse { error ->
            logger.warn("Hardware acceleration init failed", error)
            HardwareRaySupport.disableAfterFailure(error.message ?: "acceleration init failed")
            null
        }

    fun bindingsFor(candidate: VulkanContext): Bindings? = synchronized(accelerationLock) {
        val activeContext = context ?: return@synchronized null
        if (activeContext !== candidate) return@synchronized null
        val active = acceleration ?: return@synchronized null
        if (!active.ready) return@synchronized null
        val anchor = committedAnchor ?: return@synchronized null
        val pin = active.pinCommittedScene() ?: return@synchronized null
        Bindings(activeContext, active.tlasHandle(), active.geometryTableHandle(), active.geometryTableOffset(),
            active.geometryTableSize(), anchor.version, invalidationEpoch.get(), pin)
    }

    fun debugSnapshot(): AccelDebugSnapshot? = synchronized(accelerationLock) { acceleration?.debugSnapshot() }

    override fun close() = synchronized(accelerationLock) { closeResources() }

    private fun closeResources() {
        committedAnchor = null
        acceleration?.close()
        acceleration = null
        context = null
    }
}

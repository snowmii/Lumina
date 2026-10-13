package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.anchor.StationaryWorldAnchor

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture
import me.snowmii.lumina.engine.material.DynamicRayTextures
import me.snowmii.vklib.api.GpuCompletionToken
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextListeners
import net.minecraft.core.BlockPos
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/** Shared low-level BLAS/TLAS owner consumed by final giver/taker GI. */
object HardwareRayAcceleration : AutoCloseable {
    class Bindings(
        val context: VulkanContext,
        val tlasHandle: Long,
        val geometryTableHandle: Long,
        val geometryTableOffset: Long,
        val geometryTableSize: Long,
        val anchorVersion: Long,
        val sceneEpoch: Long,
        private val releasePin: (GpuCompletionToken?) -> Unit,
    ) : AutoCloseable {
        private var live = true
        private var submittedToken: GpuCompletionToken? = null

        fun markSubmitted(token: GpuCompletionToken) {
            check(live) { "acceleration bindings are closed" }
            submittedToken = token
        }

        override fun close() {
            if (!live) return
            live = false
            releasePin(submittedToken)
        }
    }

    private val logger = LoggerFactory.getLogger("lumina-hwrt")
    private var context: VulkanContext? = null
    private var acceleration: SceneAcceleration? = null
    private val accelerationLock = Any()
    private var lastPressureWarningNanos = 0L
    private val invalidationEpoch = AtomicLong()
    private var committedAnchor: StationaryWorldAnchor? = null
    private var residencyCheck: (Long, Int) -> Boolean = { _, _ -> false }
    private val streamingBudget = me.snowmii.lumina.engine.accel.streaming.BlasStreamingBudget(
        SceneAcceleration.MAX_BLAS_TRIANGLES_PER_FRAME,
    )

    internal fun recordGpuBuild(frame: Long, nanos: Long) = streamingBudget.recordGpu(frame, nanos)

    internal fun worldAnchor(): StationaryWorldAnchor? = synchronized(accelerationLock) { committedAnchor }

    init {
        VulkanContextListeners.onRegistered { registered ->
            synchronized(accelerationLock) {
                runCatching {
                    closeResources()
                    context = registered
                    acceleration = SceneAcceleration(registered).also { residencyCheck = it::isResidentUpToDate }
                    invalidationEpoch.incrementAndGet()
                }.onFailure { error ->
                    runCatching { closeResources() }
                    logger.warn("Hardware acceleration init failed", error)
                }
            }
        }
    }

    /** Force object initialization before Vulkan context registration. */
    fun install() = Unit

    fun beginFrame() {
        synchronized(accelerationLock) {
            acceleration?.beginFrame()
        }
    }

    /** Resource reloads can destroy textures and AS backing buffers before the next frame. */
    fun waitForDeviceIdle() {
        synchronized(accelerationLock) {
            context?.waitForDeviceIdle()
        }
    }

    /** Sync BLAS/TLAS once per frame before giver/taker transport consumes it. */
    fun prepare(hwScene: HardwareRayScene, cameraBlock: BlockPos): Boolean {
        return prepare(hwScene, cameraBlock.x.toDouble(), cameraBlock.y.toDouble(), cameraBlock.z.toDouble())
    }

    fun prepare(hwScene: HardwareRayScene, cameraX: Double, cameraY: Double, cameraZ: Double): Boolean {
        val lockWait = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_LOCK)
        return synchronized(accelerationLock) {
            lockWait.close()
            val before = hwScene.buildScheduler.completedBuilds
            val ready = prepareLocked(hwScene, cameraX, cameraY, cameraZ)
            if (LuminaFrameProfiler.isCapturing()) {
                val scheduler = hwScene.buildScheduler
                LuminaFrameProfiler.recordStreaming(me.snowmii.lumina.StreamingFrameStats(
                    scheduler.pendingBuildCount, scheduler.readyBuildCount, scheduler.offeredBuilds,
                    scheduler.completedBuilds, scheduler.lastCandidateChecks, streamingBudget.triangleAllowance,
                    if (scheduler.completedBuilds > before) scheduler.lastQueueLatencyNanos else 0L,
                    if (java.lang.Boolean.getBoolean("lumina.profile.streamingScenario")) me.snowmii.lumina.StreamingProfileScenario.phase else null,
                    scheduler.completedBlases, scheduler.offeredTriangles, scheduler.completedTriangles,
                ))
            }
            ready
        }
    }

    private fun prepareLocked(hwScene: HardwareRayScene, cameraX: Double, cameraY: Double, cameraZ: Double): Boolean {
        if (!HardwareRaySupport.available()) return false
        val active = acceleration ?: return false
        // Pair the acceleration owner with the context that created it. Reading the
        // registry independently can combine a new device with old AS handles while
        // context-listener replacement is in progress.
        val activeContext = context ?: return false
        if (hwScene.consumeInvalidate()) {
            active.invalidateAll()
            streamingBudget.clear()
            committedAnchor = null
            invalidationEpoch.incrementAndGet()
        }
        val sectionX = kotlin.math.floor(cameraX / 16.0).toInt()
        val sectionY = kotlin.math.floor(cameraY / 16.0).toInt()
        val sectionZ = kotlin.math.floor(cameraZ / 16.0).toInt()
        val nextAnchor = committedAnchor?.select(cameraX, cameraY, cameraZ)
            ?: StationaryWorldAnchor.at(cameraX, cameraY, cameraZ)
        val sectionRadius = LuminaConfig.accelSectionRadius
        val dynamicFrame = if (LuminaConfig.dynamicGeometryTracing) DynamicGeometryCapture.frame else {
            if (DynamicGeometryCapture.frame.isNotEmpty()) DynamicGeometryCapture.clearFrame()
            emptyList()
        }
        val availableTransient = active.availableTransientBytes()
        val selection = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_SELECT).use {
            hwScene.withStableUpdates {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_CANDIDATES).use {
                    hwScene.accelerationSelection(
                        sectionX, sectionY, sectionZ,
                        active.residentKeys(),
                        residencyCheck,
                        availableTransient,
                        GeometryStore.epoch(),
                        streamingBudget.triangleAllowance,
                    )
                }
            }
        }
        if (!active.needsSync(
            nextAnchor.sectionX, nextAnchor.sectionY, nextAnchor.sectionZ, sectionRadius,
            selection.pendingUploads.isNotEmpty() || selection.pendingRetires.isNotEmpty() ||
                active.dynamicInputsChanged(dynamicFrame),
        )) {
            return active.ready
        }
        return runCatching {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_SYNC).use {
                val commandBuffer = activeContext.allocateRecordingCommandBuffer()
                val recorded = LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL).use { active.sync(
                    selection.pendingUploads,
                    selection.pendingRetires,
                    nextAnchor.sectionX, nextAnchor.sectionY, nextAnchor.sectionZ, sectionRadius,
                    commandBuffer,
                    dynamicFrame,
                ) }
                val completionToken = activeContext.enqueueOnEngineEncoder(commandBuffer)
                if (!recorded) {
                    active.abandonUploads()
                    return@use
                }
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_COMMIT).use {
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_COMMIT_SHARED).use {
                        active.markTransactionEnqueued(completionToken)
                        active.commitUploads()
                        invalidationEpoch.incrementAndGet()
                        committedAnchor = nextAnchor
                        hwScene.withStableUpdates {
                            hwScene.releaseCpuAfterAccel(active.takeRebuiltKeys())
                            hwScene.requestRecapture(active.takeCulledKeys())
                        }
                    }
                }
                streamingBudget.recordCommit(LuminaFrameProfiler.currentFrameId(),
                    active.terrainBuildTriangles, active.terrainBuildNanos)
            }
            active.ready
        }.onFailure { error ->
            active.abandonUploads()
            val oom = error.message?.contains("VkResult -2") == true ||
                error.message?.contains("OUT_OF_DEVICE_MEMORY", ignoreCase = true) == true ||
                error.message?.contains("arena exhausted", ignoreCase = true) == true ||
                error.message?.contains("ring exhausted", ignoreCase = true) == true
            if (oom) {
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

    fun invalidateForResourceReload() {
        synchronized(accelerationLock) {
            DynamicGeometryCapture.clearFrame()
            DynamicRayTextures.clear()
            acceleration?.prepareResourceReload()
            invalidationEpoch.incrementAndGet()
        }
    }

    fun invalidateForLevelChange() {
        synchronized(accelerationLock) {
            DynamicGeometryCapture.clearFrame()
            DynamicRayTextures.clear()
            acceleration?.invalidateAll()
            invalidationEpoch.incrementAndGet()
            streamingBudget.clear()
            committedAnchor = null
        }
    }

    fun bindingsFor(candidate: VulkanContext): Bindings? =
        synchronized(accelerationLock) {
            val activeContext = context ?: return@synchronized null
            if (activeContext !== candidate) return@synchronized null
            val active = acceleration ?: return@synchronized null
            if (!active.ready) return@synchronized null
            val anchor = committedAnchor ?: return@synchronized null
            val pin = active.pinCommittedScene()
            Bindings(
                activeContext,
                active.tlasHandle(),
                active.geometryTableHandle(),
                active.geometryTableOffset(),
                active.geometryTableSize(),
                anchor.version,
                invalidationEpoch.get(),
            ) { token ->
                if (token != null) pin.markSubmitted(token)
                pin.close()
            }
        }

    fun debugSnapshot(): AccelDebugSnapshot? = synchronized(accelerationLock) {
        acceleration?.debugSnapshot()
    }

    override fun close() {
        synchronized(accelerationLock) {
            closeResources()
        }
    }

    private fun closeResources() {
        streamingBudget.clear()
        committedAnchor = null
        residencyCheck = { _, _ -> false }
        acceleration?.close()
        acceleration = null
        context = null
    }
}

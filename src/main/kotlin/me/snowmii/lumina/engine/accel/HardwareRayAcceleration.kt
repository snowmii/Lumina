package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.vklib.api.GpuCompletionToken
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextListeners
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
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
    private val invalidationEpoch = AtomicLong()

    init {
        VulkanContextListeners.onRegistered { registered ->
            synchronized(accelerationLock) {
                runCatching {
                    closeResources()
                    context = registered
                    acceleration = SceneAcceleration(registered)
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
    fun prepare(hwScene: HardwareRayScene, cameraBlock: BlockPos): Boolean =
        synchronized(accelerationLock) {
            prepareLocked(hwScene, cameraBlock)
        }

    private fun prepareLocked(hwScene: HardwareRayScene, cameraBlock: BlockPos): Boolean {
        if (!HardwareRaySupport.available()) return false
        val active = acceleration ?: return false
        // Pair the acceleration owner with the context that created it. Reading the
        // registry independently can combine a new device with old AS handles while
        // context-listener replacement is in progress.
        val activeContext = context ?: return false
        if (hwScene.consumeInvalidate()) {
            active.invalidateAll()
            invalidationEpoch.incrementAndGet()
        }
        val sectionX = SectionPos.blockToSectionCoord(cameraBlock.x)
        val sectionY = SectionPos.blockToSectionCoord(cameraBlock.y)
        val sectionZ = SectionPos.blockToSectionCoord(cameraBlock.z)
        val sectionRadius = LuminaConfig.accelSectionRadius
        val availableTransient = active.availableTransientBytes()
        val selection = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_SELECT).use {
            hwScene.withStableUpdates {
                hwScene.accelerationSelection(
                    sectionX, sectionY, sectionZ,
                    active.residentKeys(),
                    active::isResidentUpToDate,
                    availableTransient,
                    GeometryStore.epoch(),
                )
            }
        }
        if (!active.needsSync(
            sectionX, sectionY, sectionZ, sectionRadius,
            selection.hasPendingWork || selection.pendingUploads.isNotEmpty() || selection.pendingRetires.isNotEmpty(),
            selection.reachableSections,
        )) {
            return active.ready
        }
        return runCatching {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_SYNC).use {
                val commandBuffer = activeContext.allocateRecordingCommandBuffer()
                val recorded = active.sync(
                    selection.pendingUploads,
                    selection.pendingRetires,
                    sectionX, sectionY, sectionZ, sectionRadius,
                    selection.reachableSections,
                    commandBuffer,
                )
                val completionToken = activeContext.enqueueOnEngineEncoder(commandBuffer)
                if (!recorded) return@use
                active.markTransactionEnqueued(completionToken)
                active.commitUploads()
                hwScene.withStableUpdates {
                    hwScene.releaseCpuAfterAccel(active.takeRebuiltKeys())
                    hwScene.requestRecapture(active.takeCulledKeys())
                }
            }
            active.ready
        }.onFailure { error ->
            active.abandonUploads()
            val oom = error.message?.contains("VkResult -2") == true ||
                error.message?.contains("OUT_OF_DEVICE_MEMORY", ignoreCase = true) == true ||
                error.message?.contains("arena exhausted", ignoreCase = true) == true ||
                error.message?.contains("ring exhausted", ignoreCase = true) == true
            if (oom) {
                logger.warn("Hardware accel VRAM pressure (will retry): {}", error.message)
            } else {
                logger.warn("Hardware accel sync failed; disabling HW rays for this session", error)
                HardwareRaySupport.disableAfterFailure(error.message ?: "accel sync failed")
            }
        }.getOrDefault(false)
    }

    fun invalidateForResourceReload() {
        synchronized(accelerationLock) {
            acceleration?.prepareResourceReload()
            invalidationEpoch.incrementAndGet()
        }
    }

    fun invalidationEpoch(): Long = invalidationEpoch.get()

    fun bindingsFor(candidate: VulkanContext): Bindings? =
        synchronized(accelerationLock) {
            val activeContext = context ?: return@synchronized null
            if (activeContext !== candidate) return@synchronized null
            val active = acceleration ?: return@synchronized null
            if (!active.ready) return@synchronized null
            val pin = active.pinCommittedScene()
            Bindings(
                activeContext,
                active.tlasHandle(),
                active.geometryTableHandle(),
                active.geometryTableOffset(),
                active.geometryTableSize(),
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
        acceleration?.close()
        acceleration = null
        context = null
    }
}

package me.snowmii.lumina.engine

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextListeners
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/** Shared low-level BLAS/TLAS owner consumed by final giver/taker GI. */
internal object HardwareRayAcceleration : AutoCloseable {
	private val logger = LoggerFactory.getLogger("lumina-hwrt")
	private var context: VulkanContext? = null
	private var acceleration: SceneAcceleration? = null
	private val invalidationEpoch = AtomicLong()

	init {
		VulkanContextListeners.onRegistered { registered ->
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

	/** Force object initialization before Vulkan context registration. */
	fun install() = Unit

	fun beginFrame() {
		acceleration?.beginFrame()
	}

	/** Resource reloads can destroy textures and AS backing buffers before the next frame. */
	fun waitForDeviceIdle() {
		context?.waitForDeviceIdle()
	}

	/** Sync BLAS/TLAS once per frame before giver/taker transport consumes it. */
	fun prepare(hwScene: HardwareRayScene, cameraBlock: BlockPos): Boolean {
		if (!HardwareRaySupport.available()) return false
		val active = acceleration ?: return false
		val activeContext = HardwareRaySupport.context() ?: return false
		if (hwScene.consumeInvalidate()) {
			active.invalidateAll()
			invalidationEpoch.incrementAndGet()
		}
		val sectionX = SectionPos.blockToSectionCoord(cameraBlock.x)
		val sectionY = SectionPos.blockToSectionCoord(cameraBlock.y)
		val sectionZ = SectionPos.blockToSectionCoord(cameraBlock.z)
		val sectionRadius = LuminaConfig.accelSectionRadius
		return hwScene.withStableUpdates {
			val pending = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_SELECT).use {
				hwScene.pendingUploads(sectionX, sectionY, sectionZ)
			}
			if (!active.needsSync(sectionX, sectionY, sectionZ, sectionRadius, pending.isNotEmpty())) {
				return@withStableUpdates active.ready
			}
			runCatching {
				LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_SYNC).use {
					val commandBuffer = activeContext.allocateRecordingCommandBuffer()
					active.sync(pending, sectionX, sectionY, sectionZ, sectionRadius, commandBuffer)
					activeContext.enqueueOnEngineEncoder(commandBuffer)
				}
				LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_COMMIT).use {
					active.commitUploads()
					hwScene.releaseCpuAfterAccel(active.takeRebuiltKeys())
					hwScene.requestRecapture(active.takeCulledKeys())
				}
				active.ready
			}.onFailure { error ->
				active.abandonUploads()
				val oom = error.message?.contains("VkResult -2") == true ||
					error.message?.contains("OUT_OF_DEVICE_MEMORY", ignoreCase = true) == true
				if (oom) {
					logger.warn("Hardware accel VRAM pressure (will retry): {}", error.message)
				} else {
					logger.warn("Hardware accel sync failed; disabling HW rays for this session", error)
					HardwareRaySupport.disableAfterFailure(error.message ?: "accel sync failed")
				}
			}.getOrDefault(false)
		}
	}

	fun invalidateCanonicalEpoch() {
		acceleration?.invalidateCanonicalEpoch()
		invalidationEpoch.incrementAndGet()
	}

	fun invalidationEpoch(): Long = invalidationEpoch.get()
	fun tlasHandle(): Long = acceleration?.takeIf { it.ready }?.tlasHandle() ?: 0L
	fun geometryTableHandle(): Long = acceleration?.geometryTableHandle() ?: 0L
	fun currentSectionInstanceId(): Int = acceleration?.currentSectionInstanceId() ?: -1
	fun debugSnapshot(): AccelDebugSnapshot? = acceleration?.debugSnapshot()

	override fun close() {
		closeResources()
	}

	private fun closeResources() {
		acceleration?.close()
		acceleration = null
		context = null
	}
}

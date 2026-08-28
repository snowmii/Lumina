package me.snowmii.lumina.engine
import me.snowmii.lumina.*

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.vklib.api.VulkanContextListeners
import net.minecraft.core.BlockPos
import org.joml.Matrix4f
import org.joml.Vector3f
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory

/** Vulkan compute ray passes using ray-query (HW) with software DDA fallbacks elsewhere. */
object HardwareRayTracer {
	private val logger = LoggerFactory.getLogger("lumina-hwrt")
	private var sunPipeline: HardwareRayPipeline? = null
	private var emissivePipeline: HardwareRayPipeline? = null
	private var ambientPipeline: HardwareRayPipeline? = null
	private var ambientDebugPipeline: HardwareRayPipeline? = null
	private var sunOutput: HardwareRayOutput? = null
	private var emissiveOutput: HardwareRayOutput? = null
	private var ambientOutput: HardwareRayOutput? = null
	private var ambientDebugOutput: HardwareRayOutput? = null
	private var sceneAcceleration: SceneAcceleration? = null
	private var loggedTraceFailure = false
	private var loggedEmissiveFailure = false
	private var loggedAmbientFailure = false
	private var settingsScratch: java.nio.ByteBuffer? = null

	private fun settingsBuffer(): java.nio.ByteBuffer {
		val existing = settingsScratch
		if (existing != null) return existing.clear()
		return org.lwjgl.system.MemoryUtil.memAlloc(HardwareRayPipeline.SETTINGS_SIZE).also { settingsScratch = it }
	}

	internal fun clearFailureLogs() {
		loggedTraceFailure = false
		loggedEmissiveFailure = false
		loggedAmbientFailure = false
	}

	fun beginFrame() {
		sceneAcceleration?.beginFrame()
	}

	/** Sync BLAS/TLAS once per frame before any HW trace pass. */
	fun prepareSceneAcceleration(hwScene: HardwareRayScene, cameraBlock: BlockPos): Boolean {
		if (!HardwareRaySupport.available()) return false
		val acceleration = sceneAcceleration ?: return false
		val context = HardwareRaySupport.context() ?: return false
		if (hwScene.consumeInvalidate()) {
			acceleration.invalidateAll()
		}
		val sectionX = net.minecraft.core.SectionPos.blockToSectionCoord(cameraBlock.x)
		val sectionY = net.minecraft.core.SectionPos.blockToSectionCoord(cameraBlock.y)
		val sectionZ = net.minecraft.core.SectionPos.blockToSectionCoord(cameraBlock.z)
		val sectionRadius = LuminaConfig.accelSectionRadius
		val pending = hwScene.pendingUploads(sectionX, sectionY, sectionZ)
		if (!acceleration.needsSync(sectionX, sectionY, sectionZ, sectionRadius, pending.isNotEmpty())) {
			return acceleration.ready
		}
		return runCatching {
			val commandBuffer = context.allocateRecordingCommandBuffer()
			acceleration.sync(pending, sectionX, sectionY, sectionZ, sectionRadius, commandBuffer)
			context.enqueueOnEngineEncoder(commandBuffer)
			acceleration.commitUploads()
			hwScene.releaseCpuAfterAccel(acceleration.takeRebuiltKeys())
			hwScene.requestRecapture(acceleration.takeCulledKeys())
			acceleration.ready
		}.onFailure { error ->
			acceleration.abandonUploads()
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

	private fun currentTlas(): Long {
		val acceleration = sceneAcceleration ?: return 0L
		return if (acceleration.ready) acceleration.tlasHandle() else 0L
	}

	fun accelDebugSnapshot(): AccelDebugSnapshot? = sceneAcceleration?.debugSnapshot()

	private fun closeResources() {
		// Scene wait-idles its device before any resource used by pending frames is destroyed.
		sceneAcceleration?.close(); sceneAcceleration = null
		sunPipeline?.close(); sunPipeline = null
		emissivePipeline?.close(); emissivePipeline = null
		ambientPipeline?.close(); ambientPipeline = null
		ambientDebugPipeline?.close(); ambientDebugPipeline = null
		sunOutput?.close(); sunOutput = null
		emissiveOutput?.close(); emissiveOutput = null
		ambientOutput?.close(); ambientOutput = null
		ambientDebugOutput?.close(); ambientDebugOutput = null
	}

	init {
		VulkanContextListeners.onRegistered { context ->
			runCatching {
					closeResources()
					sunPipeline = HardwareRayPipeline(
						context,
						descriptorCount = 14,
						tlasBinding = 5,
						attrBinding = 7,
					)
					emissivePipeline = HardwareRayPipeline(
						context,
						"assets/lumina/shaders/emissive_ray_hw.spv",
						descriptorCount = 12,
						tlasBinding = 5,
						attrBinding = 9,
					)
					ambientPipeline = HardwareRayPipeline(
						context,
						"assets/lumina/shaders/ambient_ray_hw.spv",
						descriptorCount = 14,
						tlasBinding = 5,
						attrBinding = 7,
					)
					ambientDebugPipeline = HardwareRayPipeline(
						context,
						"assets/lumina/shaders/ray_debug_hw.spv",
						descriptorCount = 9,
						tlasBinding = 5,
						attrBinding = 7,
					)
					sunOutput = HardwareRayOutput(context)
					emissiveOutput = HardwareRayOutput(context)
					ambientOutput = HardwareRayOutput(context)
					ambientDebugOutput = HardwareRayOutput(context)
					sceneAcceleration = SceneAcceleration(context)
					logger.info("Hardware sun, emissive, and ambient compute initialized")
				}.onFailure {
					logger.warn("Hardware ray compute init failed; using software rays", it)
					runCatching { closeResources() }
				}
		}
	}

	fun traceSunVisibility(frame: SunRayFrame): Boolean {
		if (!HardwareRaySupport.available()) return false
		val context = HardwareRaySupport.context() ?: return false
			val compute = sunPipeline ?: return false
			val rayOutput = sunOutput ?: return false
		return runCatching {
			val commandBuffer = context.allocateRecordingCommandBuffer()
			val settings = buildSunSettings(frame)
			compute.writeSettings(settings)
			val storageOutput = rayOutput.ensure(frame.width, frame.height)
			val destination = requireBinding(frame.output)
			rayOutput.transitionLayoutIfNeeded(commandBuffer)
			recordRenderInputBarrier(commandBuffer)
			val tlas = currentTlas()
			if (tlas == 0L) {
				context.enqueueOnEngineEncoder(commandBuffer)
				return@runCatching false
			}
			compute.updateFrameBindings(
				requireBinding(frame.albedo),
				requireBinding(frame.normal),
				requireBinding(frame.depth),
				storageOutput,
				tlas,
				sceneAcceleration?.nonOpaqueAttrsHandle() ?: 0L,
				extraTextures = listOf(
					requireBinding(frame.blockAtlas),
					requireBinding(frame.position),
					requireBinding(frame.specularAlbedo),
					requireBinding(frame.materialNormalAo),
					requireBinding(frame.materialSpecularRoughness),
					requireBinding(frame.materialProperties),
					requireBinding(frame.primaryMaterial),
				),
			)
			compute.dispatch(commandBuffer, frame.width, frame.height)
			rayOutput.copyTo(commandBuffer, destination)
			context.enqueueOnEngineEncoder(commandBuffer)
			true
		}.onFailure { error ->
			if (!loggedTraceFailure) {
				logger.warn("Hardware sun trace failed; falling back to software rays", error)
				loggedTraceFailure = true
			}
			HardwareRaySupport.disableAfterFailure(error.message ?: "hardware trace failed")
		}.getOrDefault(false)
	}

	fun traceEmissive(frame: EmissiveRayFrame): Boolean {
		if (!HardwareRaySupport.available() || frame.emissiveCount <= 0) return false
		val context = HardwareRaySupport.context() ?: return false
		val compute = emissivePipeline ?: return false
		val rayOutput = emissiveOutput ?: return false
		val scene = frame.hwScene.emissiveBindings() ?: return false

		return runCatching {
			val commandBuffer = context.allocateRecordingCommandBuffer()
			val settings = buildEmissiveSettings(frame)
			compute.writeSettings(settings)
			val storageOutput = rayOutput.ensure(frame.width, frame.height)
			val destination = requireBinding(frame.output)
			rayOutput.transitionLayoutIfNeeded(commandBuffer)
			recordRenderInputBarrier(commandBuffer)
			val tlas = currentTlas()
			if (tlas == 0L) {
				context.enqueueOnEngineEncoder(commandBuffer)
				return@runCatching false
			}
			compute.updateFrameBindings(
				requireBinding(frame.albedo),
				requireBinding(frame.normal),
				requireBinding(frame.depth),
				storageOutput,
				tlas,
				sceneAcceleration?.nonOpaqueAttrsHandle() ?: 0L,
				extraTextures = listOf(
					requireBinding(scene.emissives),
					requireBinding(scene.emissiveRanges),
					requireBinding(frame.blockAtlas),
					requireBinding(frame.position),
					requireBinding(frame.materialProperties),
				),
			)
			compute.dispatch(commandBuffer, frame.width, frame.height)
			rayOutput.copyTo(commandBuffer, destination)
			context.enqueueOnEngineEncoder(commandBuffer)
			true
		}.onFailure { error ->
			if (!loggedEmissiveFailure) {
				logger.warn("Hardware emissive trace failed; falling back to software rays", error)
				loggedEmissiveFailure = true
			}
		}.getOrDefault(false)
	}

	fun traceAmbient(frame: AmbientRayFrame): Boolean {
		if (!HardwareRaySupport.available()) return false
		val debugMode = ambientDebugMode()
		val context = HardwareRaySupport.context() ?: return false
		val debug = debugMode != 0
		val compute = (if (debug) ambientDebugPipeline else ambientPipeline) ?: return false
		val rayOutput = (if (debug) ambientDebugOutput else ambientOutput) ?: return false

		return runCatching {
			val commandBuffer = context.allocateRecordingCommandBuffer()
			val settings = if (debug) buildRayDebugSettings(frame, debugMode) else buildAmbientSettings(frame)
			compute.writeSettings(settings)
			val storageOutput = rayOutput.ensure(frame.width, frame.height)
			val destination = requireBinding(frame.output)
			rayOutput.transitionLayoutIfNeeded(commandBuffer)
			recordRenderInputBarrier(commandBuffer)
			val tlas = currentTlas()
			if (tlas == 0L) {
				context.enqueueOnEngineEncoder(commandBuffer)
				return@runCatching false
			}
			if (debug) {
				compute.updateFrameBindings(
					requireBinding(frame.albedo),
					requireBinding(frame.normal),
					requireBinding(frame.depth),
					storageOutput,
					tlas,
					sceneAcceleration?.nonOpaqueAttrsHandle() ?: 0L,
					extraTextures = listOf(
						requireBinding(frame.blockAtlas),
						requireBinding(frame.position),
					),
				)
			} else {
				compute.updateFrameBindings(
					requireBinding(frame.albedo),
					requireBinding(frame.normal),
					requireBinding(frame.depth),
					storageOutput,
					tlas,
					sceneAcceleration?.nonOpaqueAttrsHandle() ?: 0L,
					extraTextures = listOf(
						requireBinding(frame.blockAtlas),
						requireBinding(frame.position),
						requireBinding(frame.specularAlbedo),
						requireBinding(frame.materialNormalAo),
						requireBinding(frame.materialSpecularRoughness),
						requireBinding(frame.materialProperties),
						requireBinding(frame.primaryMaterial),
					),
				)
			}
			compute.dispatch(commandBuffer, frame.width, frame.height)
			rayOutput.copyTo(commandBuffer, destination)
			context.enqueueOnEngineEncoder(commandBuffer)
			true
		}.onFailure { error ->
			if (!loggedAmbientFailure) {
				logger.warn("Hardware ambient trace failed", error)
				loggedAmbientFailure = true
			}
		}.getOrDefault(false)
	}

	private fun recordRenderInputBarrier(commandBuffer: VkCommandBuffer) {
		MemoryStack.stackPush().use { stack ->
			val barrier = org.lwjgl.vulkan.VkMemoryBarrier.calloc(1, stack)
			barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
			barrier[0].srcAccessMask(
				VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT or
					VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT or
					VK10.VK_ACCESS_TRANSFER_WRITE_BIT
			)
			barrier[0].dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
			VK10.vkCmdPipelineBarrier(
				commandBuffer,
				VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or
					VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or
					VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT or
					VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				0,
				barrier,
				null,
				null,
			)
		}
	}

	private fun buildSunSettings(frame: SunRayFrame): java.nio.ByteBuffer {
		val buffer = settingsBuffer()
		MemoryStack.stackPush().use { stack ->
			val settings = Std140Builder.onStack(stack, HardwareRayPipeline.SETTINGS_SIZE)
				.putVec4(
					frame.sunDirection.x,
					frame.sunDirection.y,
					frame.sunDirection.z,
					frame.sunIntensity,
				)
				.putMat4f(frame.viewToWorld)
				.putMat4f(frame.projection)
				.putIVec4(
					frame.cameraBlockPosition.x,
					frame.cameraBlockPosition.y,
					frame.cameraBlockPosition.z,
					LuminaConfig.accelBlockRadius,
				)
				.putVec4(
					frame.cameraOffset.x,
					frame.cameraOffset.y,
					frame.cameraOffset.z,
					frame.blockLightIntensity,
				)
				.putIVec4(0, frame.frameIndex, 0, 0)
				.putVec4(frame.maxBounces.toFloat(), 0f, 0f, 0f)
				.putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, 0f)
				.get()
			buffer.put(settings).flip()
		}
		return buffer
	}

	private fun buildEmissiveSettings(frame: EmissiveRayFrame): java.nio.ByteBuffer {
		val buffer = settingsBuffer()
		MemoryStack.stackPush().use { stack ->
			val settings = Std140Builder.onStack(stack, HardwareRayPipeline.SETTINGS_SIZE)
				.putVec4(0f, 0f, 0f, 0f)
				.putMat4f(frame.viewToWorld)
				.putMat4f(frame.projection)
				.putIVec4(
					frame.cameraBlockPosition.x,
					frame.cameraBlockPosition.y,
					frame.cameraBlockPosition.z,
					0,
				)
				.putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
				.putIVec4(
					frame.emissiveCount,
					frame.frameIndex,
					LuminaConfig.lightReguess.coerceIn(0, 8),
					frame.raysPerPixel,
				)
				.putVec4(0f, 0f, 0f, 0f)
				.get()
			buffer.put(settings).flip()
		}
		return buffer
	}

	fun ambientDebugActive(): Boolean = ambientDebugMode() != 0

	fun ambientNormalDebugActive(): Boolean = ambientDebugMode() == 1

	private fun ambientDebugMode(): Int {
		val debug = net.minecraft.client.Minecraft.getInstance().debugEntries
		return when {
			debug.isCurrentlyEnabled(Lumina.CURRENT_BLAS_DEPTH_DEBUG) -> 3
			debug.isCurrentlyEnabled(Lumina.CURRENT_BLAS_WIREFRAME_DEBUG) -> 2
			debug.isCurrentlyEnabled(Lumina.AMBIENT_NORMAL_DEBUG) -> 1
			else -> 0
		}
	}

	private fun buildAmbientSettings(frame: AmbientRayFrame): java.nio.ByteBuffer =
		buildAmbientSettings(frame, 0, -1)

	private fun buildRayDebugSettings(frame: AmbientRayFrame, debugMode: Int): java.nio.ByteBuffer =
		buildAmbientSettings(frame, debugMode, sceneAcceleration?.currentSectionInstanceId() ?: -1)

	private fun buildAmbientSettings(
		frame: AmbientRayFrame,
		mode: Int,
		targetInstance: Int,
	): java.nio.ByteBuffer {
		val buffer = settingsBuffer()
		MemoryStack.stackPush().use { stack ->
			val settings = Std140Builder.onStack(stack, HardwareRayPipeline.SETTINGS_SIZE)
				.putVec4(
					frame.maxBlocks.toFloat(),
					frame.maxBounces.toFloat(),
					0f,
					0f,
				)
				.putMat4f(frame.viewToWorld)
				.putMat4f(frame.projection)
				.putIVec4(
					frame.cameraBlockPosition.x,
					frame.cameraBlockPosition.y,
					frame.cameraBlockPosition.z,
					targetInstance,
				)
				.putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
				.putIVec4(
					mode,
					frame.frameIndex,
					LuminaConfig.lightReguess.coerceIn(0, 8),
					frame.raysPerPixel,
				)
				.putVec4(frame.skyColor.x, frame.skyColor.y, frame.skyColor.z, 0f)
				.putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, 0f)
				.get()
			buffer.put(settings).flip()
		}
		return buffer
	}
}

data class SunRayFrame(
	val albedo: GpuTextureView,
	val normal: GpuTextureView,
	val position: GpuTextureView,
	val depth: GpuTextureView,
	val output: GpuTextureView,
	val blockAtlas: GpuTextureView,
	val specularAlbedo: GpuTextureView,
	val primaryMaterial: GpuTextureView,
	val materialNormalAo: GpuTextureView,
	val materialSpecularRoughness: GpuTextureView,
	val materialProperties: GpuTextureView,
	val width: Int,
	val height: Int,
	val sunDirection: Vector3f,
	val sunIntensity: Float,
	val viewToWorld: Matrix4f,
	val projection: Matrix4f,
	val cameraBlockPosition: BlockPos,
	val cameraOffset: Vector3f,
	val viewEyeOffset: Vector3f,
	val blockLightIntensity: Float,
	val frameIndex: Int,
	val maxBounces: Int,
)

data class EmissiveRayFrame(
	val hwScene: HardwareRayScene,
	val albedo: GpuTextureView,
	val normal: GpuTextureView,
	val position: GpuTextureView,
	val depth: GpuTextureView,
	val output: GpuTextureView,
	val blockAtlas: GpuTextureView,
	val materialProperties: GpuTextureView,
	val width: Int,
	val height: Int,
	val viewToWorld: Matrix4f,
	val projection: Matrix4f,
	val cameraBlockPosition: BlockPos,
	val cameraOffset: Vector3f,
	val blockLightIntensity: Float,
	val emissiveCount: Int,
	val frameIndex: Int,
	val raysPerPixel: Int,
)

data class AmbientRayFrame(
	val hwScene: HardwareRayScene,
	val albedo: GpuTextureView,
	val normal: GpuTextureView,
	val position: GpuTextureView,
	val depth: GpuTextureView,
	val output: GpuTextureView,
	val blockAtlas: GpuTextureView,
	val specularAlbedo: GpuTextureView,
	val primaryMaterial: GpuTextureView,
	val materialNormalAo: GpuTextureView,
	val materialSpecularRoughness: GpuTextureView,
	val materialProperties: GpuTextureView,
	val width: Int,
	val height: Int,
	val viewToWorld: Matrix4f,
	val projection: Matrix4f,
	val cameraBlockPosition: BlockPos,
	val cameraOffset: Vector3f,
	val viewEyeOffset: Vector3f,
	val blockLightIntensity: Float,
	val frameIndex: Int,
	val raysPerPixel: Int,
	val maxBlocks: Int,
	val maxBounces: Int,
	val skyColor: Vector3f,
)


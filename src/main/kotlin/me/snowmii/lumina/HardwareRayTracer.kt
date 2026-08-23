package me.snowmii.lumina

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

/** Vulkan compute sun pass using the same DDA and shading as the fragment fallback. */
object HardwareRayTracer {
	private val logger = LoggerFactory.getLogger("lumina-hwrt")
	private var sunPipeline: HardwareRayPipeline? = null
	private var emissivePipeline: HardwareRayPipeline? = null
	private var sunOutput: HardwareRayOutput? = null
	private var emissiveOutput: HardwareRayOutput? = null
	private var sceneAcceleration: SceneAcceleration? = null
	private var loggedTraceFailure = false
	private var loggedEmissiveFailure = false

	internal fun clearFailureLogs() {
		loggedTraceFailure = false
		loggedEmissiveFailure = false
	}

	init {
		VulkanContextListeners.onRegistered { context ->
			runCatching {
					sunPipeline?.close()
					emissivePipeline?.close()
					sunOutput?.close()
					emissiveOutput?.close()
					sunPipeline = HardwareRayPipeline(
						context,
						descriptorCount = 8,
						tlasBinding = 5,
						attrBinding = 7,
					)
					emissivePipeline = HardwareRayPipeline(
						context,
						"assets/lumina/shaders/emissive_ray_hw.spv",
						descriptorCount = 10,
						tlasBinding = 5,
						attrBinding = 9,
					)
					sunOutput = HardwareRayOutput(context)
					emissiveOutput = HardwareRayOutput(context)
					sceneAcceleration?.close()
					sceneAcceleration = SceneAcceleration(context)
					logger.info("Hardware sun and emissive compute initialized")
				}.onFailure {
					logger.warn("Hardware ray compute init failed; using software rays", it)
					sunPipeline?.close()
					emissivePipeline?.close()
					sunOutput?.close()
					emissiveOutput?.close()
					sunPipeline = null
					emissivePipeline = null
					sunOutput = null
					emissiveOutput = null
					sceneAcceleration?.close()
					sceneAcceleration = null
			}
		}
	}

	fun traceSunVisibility(frame: SunRayFrame): Boolean {
		if (!HardwareRaySupport.available()) return false
		val context = HardwareRaySupport.context() ?: return false
			val compute = sunPipeline ?: return false
			val rayOutput = sunOutput ?: return false
		val scene = frame.rayScene.sceneBindings() ?: return false

		return runCatching {
			val commandBuffer = context.allocateRecordingCommandBuffer()
			val settings = buildSettings(frame)
			try {
				compute.writeSettings(settings)
			} finally {
				org.lwjgl.system.MemoryUtil.memFree(settings)
			}
			val storageOutput = rayOutput.ensure(frame.width, frame.height)
			val destination = requireBinding(frame.output)
			rayOutput.transitionLayoutIfNeeded(commandBuffer)
			recordRenderInputBarrier(commandBuffer)
			val tlas = syncAcceleration(frame.rayScene, frame.cameraBlockPosition, commandBuffer)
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
				requireBinding(frame.blockAtlas),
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
		val scene = frame.rayScene.sceneBindings() ?: return false

		return runCatching {
			val commandBuffer = context.allocateRecordingCommandBuffer()
			val settings = buildEmissiveSettings(frame)
			try {
				compute.writeSettings(settings)
			} finally {
				org.lwjgl.system.MemoryUtil.memFree(settings)
			}
			val storageOutput = rayOutput.ensure(frame.width, frame.height)
			val destination = requireBinding(frame.output)
			rayOutput.transitionLayoutIfNeeded(commandBuffer)
			recordRenderInputBarrier(commandBuffer)
			val tlas = syncAcceleration(frame.rayScene, frame.cameraBlockPosition, commandBuffer)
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
				requireBinding(scene.emissives),
				requireBinding(scene.emissiveRanges),
				requireBinding(frame.blockAtlas),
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


	private fun syncAcceleration(
		rayScene: RayScene,
		cameraBlock: BlockPos,
		commandBuffer: VkCommandBuffer,
	): Long {
		val acceleration = sceneAcceleration ?: return 0L
		val sectionX = net.minecraft.core.SectionPos.blockToSectionCoord(cameraBlock.x)
		val sectionY = net.minecraft.core.SectionPos.blockToSectionCoord(cameraBlock.y)
		val sectionZ = net.minecraft.core.SectionPos.blockToSectionCoord(cameraBlock.z)
		acceleration.sync(rayScene.accelInputs(sectionX, sectionY, sectionZ), cameraBlock.x, cameraBlock.y, cameraBlock.z, commandBuffer)
		return if (acceleration.ready) acceleration.tlasHandle() else 0L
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

	private fun buildSettings(frame: SunRayFrame): java.nio.ByteBuffer {
		val bytes = HW_SUN_SETTINGS_SIZE
		val buffer = org.lwjgl.system.MemoryUtil.memAlloc(bytes)
		MemoryStack.stackPush().use { stack ->
			val settings = Std140Builder.onStack(stack, bytes)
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
					frame.rayScene.trianglePageHeight,
				)
				.putVec4(
					frame.cameraOffset.x,
					frame.cameraOffset.y,
					frame.cameraOffset.z,
					frame.blockLightIntensity,
				)
				.get()
			buffer.put(settings).flip()
		}
		return buffer
	}

	private fun buildEmissiveSettings(frame: EmissiveRayFrame): java.nio.ByteBuffer {
		val buffer = org.lwjgl.system.MemoryUtil.memAlloc(HW_SUN_SETTINGS_SIZE)
		MemoryStack.stackPush().use { stack ->
			val settings = Std140Builder.onStack(stack, HW_SUN_SETTINGS_SIZE)
				.putVec4(0f, 0f, 0f, 0f)
				.putMat4f(frame.viewToWorld)
				.putMat4f(frame.projection)
				.putIVec4(
					frame.cameraBlockPosition.x,
					frame.cameraBlockPosition.y,
					frame.cameraBlockPosition.z,
					frame.rayScene.trianglePageHeight,
				)
				.putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
				.putIVec4(
					frame.emissiveCount,
					frame.frameIndex,
					if (Lumina.lightReguess) 8 else 1,
					frame.raysPerPixel,
				)
				.get()
			buffer.put(settings).flip()
		}
		return buffer
	}
}

data class SunRayFrame(
	val rayScene: RayScene,
	val albedo: GpuTextureView,
	val normal: GpuTextureView,
	val depth: GpuTextureView,
	val output: GpuTextureView,
	val blockAtlas: GpuTextureView,
	val width: Int,
	val height: Int,
	val sunDirection: Vector3f,
	val sunIntensity: Float,
	val viewToWorld: Matrix4f,
	val projection: Matrix4f,
	val cameraBlockPosition: BlockPos,
	val cameraOffset: Vector3f,
	val blockLightIntensity: Float,
)

data class EmissiveRayFrame(
	val rayScene: RayScene,
	val albedo: GpuTextureView,
	val normal: GpuTextureView,
	val depth: GpuTextureView,
	val output: GpuTextureView,
	val blockAtlas: GpuTextureView,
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

data class RaySceneBindings(
	val voxels: GpuTextureView,
	val sectionTags: GpuTextureView,
	val triangles: GpuTextureView,
	val triangleRanges: GpuTextureView,
	val emissives: GpuTextureView,
	val emissiveRanges: GpuTextureView,
)

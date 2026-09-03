package me.snowmii.lumina.engine

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.SkylightFrame
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextListeners
import org.joml.Matrix4f
import org.joml.Vector3f
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger

/** Giver/taker transport owner and final Lumina GI renderer. */
object HardwareGiverTakerGi : AutoCloseable {
	const val PRIMARY_CAPACITY = HardwareGiverTakerGiLayout.PRIMARY_CAPACITY
	const val SOURCE_STRIDE_BYTES = HardwareGiverTakerGiLayout.SOURCE_STRIDE_BYTES
	const val CONTROL_DEBUG_BYTES = HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES
	const val PRIMARY_TABLE_BYTES = HardwareGiverTakerGiLayout.PRIMARY_TABLE_BYTES
	const val SOURCE_CHANGES_BINDING = HardwareGiverTakerGiLayout.SOURCE_CHANGES_BINDING

	private val logger = LoggerFactory.getLogger("lumina-giver-taker-gi")
	@Volatile private var context: VulkanContext? = null
	@Volatile private var state: HardwareGiverTakerGiState? = null
	private var giverPipeline: HardwareRayPipeline? = null
	private var sunGiverPipeline: HardwareRayPipeline? = null
	private var takerPipeline: HardwareRayPipeline? = null
	private var resolvePipeline: HardwareRayPipeline? = null
	private var maintenancePipeline: HardwareRayPipeline? = null
	private var takerOutput: HardwareRayOutput? = null
	private var observedAccelerationEpoch = -1L
	private val dimensionEpoch = AtomicInteger()
	private var settingsScratch: java.nio.ByteBuffer? = null
	private var descriptorRing = CompletionRing(HardwareRayPipeline.SETTINGS_RING)

	init {
		VulkanContextListeners.onRegistered { registered ->
			runCatching {
				closeResources()
				dimensionEpoch.incrementAndGet()
				context = registered
				descriptorRing = CompletionRing(HardwareRayPipeline.SETTINGS_RING)
				state = HardwareGiverTakerGiState(registered)
				giverPipeline = createPipeline(registered, "assets/lumina/shaders/giver_gi_hw.spv")
				sunGiverPipeline = createPipeline(registered, "assets/lumina/shaders/sun_giver_gi_hw.spv")
				takerPipeline = createPipeline(registered, "assets/lumina/shaders/taker_gi_hw.spv")
				resolvePipeline = createPipeline(registered, "assets/lumina/shaders/resolve_gi_hw.spv")
				maintenancePipeline = createPipeline(registered, "assets/lumina/shaders/maintain_gi_hw.spv")
				takerOutput = HardwareRayOutput(registered)
			}.onFailure {
				runCatching { closeResources() }
				logger.warn("Giver/taker GI storage init failed", it)
			}
		}
	}

	fun install() = Unit

	fun invalidate() {
		dimensionEpoch.incrementAndGet()
		state?.invalidate()
	}

	/** One command buffer: snapshot, targeted maintenance, giver, taker, resolve, copy. */
	fun render(frame: GiverTakerFrame): Boolean {
		if (System.getenv("LUMINA_DISABLE_HW_GI_DISPATCH") == "1") return false
		if (!HardwareRaySupport.available() || frame.width <= 0 || frame.height <= 0) return false
		val activeContext = context ?: return false
		val activeState = state ?: return false
		val giver = giverPipeline ?: return false
		val sunGiver = sunGiverPipeline ?: return false
		val taker = takerPipeline ?: return false
		val resolve = resolvePipeline ?: return false
		val maintenance = maintenancePipeline ?: return false
		val output = takerOutput ?: return false
		val accelerationEpoch = HardwareRayAcceleration.invalidationEpoch()
		if (observedAccelerationEpoch != accelerationEpoch) {
			observedAccelerationEpoch = accelerationEpoch
			invalidate()
		}
		val descriptorSlot = descriptorRing.acquire(activeContext.completedToken()) ?: return false
		val accelerationBindings = HardwareRayAcceleration.bindingsFor(activeContext) ?: return false
		// Drain before beginFrame: snapshot copy and targeted maintenance share one frame boundary.
		val sourceChanges = frame.hwScene.drainGiverTakerSourceChanges()
		if (sourceChanges.overflow) invalidate()
		return try {
			runCatching {
			val commandBuffer = activeContext.allocateRecordingCommandBuffer()
			activeState.beginFrame(commandBuffer)
			activeState.clearAccumulation(commandBuffer, frame.width, frame.height)
			val storageOutput = output.ensure(frame.width, frame.height)
			output.transitionLayoutIfNeeded(commandBuffer)
			recordRenderInputBarrier(commandBuffer)
			val tlas = accelerationBindings.tlasHandle
			if (tlas == 0L) {
				// Do not lose a targeted batch while acceleration is unavailable.
				if (!sourceChanges.overflow && sourceChanges.sectionKeys.isNotEmpty()) invalidate()
				val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
				descriptorRing.markUsed(descriptorSlot, token)
				accelerationBindings.markSubmitted(token)
				return@runCatching false
			}

			val settings = buildSettings(frame)
			activeState.uploadSourceChanges(
				if (sourceChanges.overflow) GiverTakerSourceChanges(LongArray(0)) else sourceChanges
			)
			activeState.barrierSourceChanges(commandBuffer)
			LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_MAINTAIN).use {
				maintenance.writeSettings(settings, descriptorSlot)
				updateBindings(maintenance, frame, storageOutput, accelerationBindings, activeState)
				maintenance.dispatchGroups(commandBuffer, (PRIMARY_CAPACITY + 63) / 64, 1, 1)
				recordComputeBarrier(commandBuffer)
			}

			if (frame.giverEnabled) LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GIVER).use {
				giver.writeSettings(settings, descriptorSlot)
				updateBindings(giver, frame, storageOutput, accelerationBindings, activeState)
				giver.dispatchGroups(commandBuffer, (PRIMARY_CAPACITY + 63) / 64, 1, 1)
				recordComputeBarrier(commandBuffer)
			}

			if (frame.giverEnabled && frame.skylight.sunIntensity > 1.0e-6f) LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GIVER).use {
				sunGiver.writeSettings(settings, descriptorSlot)
				updateBindings(sunGiver, frame, storageOutput, accelerationBindings, activeState)
				sunGiver.dispatch(commandBuffer, frame.width, frame.height)
				recordComputeBarrier(commandBuffer)
			}

			LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_TAKER).use {
				taker.writeSettings(settings, descriptorSlot)
				updateBindings(taker, frame, storageOutput, accelerationBindings, activeState)
				taker.dispatch(commandBuffer, frame.width, frame.height)
				recordComputeBarrier(commandBuffer)
			}

			LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_RESOLVE).use {
				resolve.writeSettings(settings, descriptorSlot)
				updateBindings(resolve, frame, storageOutput, accelerationBindings, activeState)
				resolve.dispatch(commandBuffer, frame.width, frame.height)
			}
			LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_COPY).use {
				output.copyTo(commandBuffer, requireBinding(frame.output))
			}
			val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
			descriptorRing.markUsed(descriptorSlot, token)
			accelerationBindings.markSubmitted(token)
			activeState.swap()
			true
			}.onFailure { error ->
				activeState.invalidate()
				logger.warn("Hardware giver/taker transport failed", error)
			}.getOrDefault(false)
		} finally {
			accelerationBindings.close()
		}
	}

	private fun updateBindings(
		pipeline: HardwareRayPipeline,
		frame: GiverTakerFrame,
		storageOutput: me.snowmii.vklib.api.ImageBinding,
		accelerationBindings: HardwareRayAcceleration.Bindings,
		activeState: HardwareGiverTakerGiState,
	) {
		pipeline.updateFrameBindings(
			requireBinding(frame.albedo), requireBinding(frame.normal), requireBinding(frame.depth), storageOutput,
			accelerationBindings.tlasHandle,
			accelerationBindings.geometryTableHandle,
			accelerationBindings.geometryTableOffset,
			accelerationBindings.geometryTableSize,
			extraTextures = listOf(
				requireBinding(frame.blockAtlas), requireBinding(frame.position), requireBinding(frame.specularAlbedo),
				requireBinding(frame.materialNormalAo), requireBinding(frame.materialSpecularRoughness),
				requireBinding(frame.materialProperties), requireBinding(frame.primaryMaterial),
				requireBinding(frame.primaryOptical),
			),
			extraStorageBuffers = mapOf(
				HardwareGiverTakerGiLayout.PRIMARY_READ_BINDING to StorageBufferBinding(activeState.primaryReadHandle()),
				HardwareGiverTakerGiLayout.PRIMARY_WRITE_BINDING to StorageBufferBinding(activeState.primaryWriteHandle()),
				HardwareGiverTakerGiLayout.RESERVED_STORAGE_BINDING_0 to StorageBufferBinding(activeState.primaryReadHandle()),
				HardwareGiverTakerGiLayout.RESERVED_STORAGE_BINDING_1 to StorageBufferBinding(activeState.primaryWriteHandle()),
				HardwareGiverTakerGiLayout.CONTROL_DEBUG_BINDING to StorageBufferBinding(activeState.controlDebugHandle()),
				HardwareGiverTakerGiLayout.ACCUMULATION_BINDING to StorageBufferBinding(activeState.accumulationHandle(frame.width, frame.height)),
				HardwareGiverTakerGiLayout.SOURCE_CHANGES_BINDING to StorageBufferBinding(activeState.sourceChangesHandle()),
				HardwareGiverTakerGiLayout.SECTION_HASH_BINDING to StorageBufferBinding(
					accelerationBindings.sectionHashHandle,
					accelerationBindings.sectionHashOffset,
					accelerationBindings.sectionHashSize,
				),
			),
		)
	}


	private fun buildSettings(frame: GiverTakerFrame): java.nio.ByteBuffer {
		val buffer = settingsScratch?.clear()
			?: org.lwjgl.system.MemoryUtil.memAlloc(HardwareRayPipeline.SETTINGS_SIZE).also { settingsScratch = it }
		MemoryStack.stackPush().use { stack ->
			val settings = Std140Builder.onStack(stack, HardwareRayPipeline.SETTINGS_SIZE)
				.putVec4(
					frame.accelMaxDistance.coerceAtLeast(0.001f),
					frame.takerMaxBounces.coerceIn(1, 8).toFloat(),
					frame.giverMaxBounces.coerceIn(1, 8).toFloat(),
					frame.giverSourcesPerFrame.coerceIn(1, PRIMARY_CAPACITY).toFloat(),
				)
				.putMat4f(frame.viewToWorld)
				.putMat4f(frame.projection)
				.putIVec4(frame.currentSectionX, frame.currentSectionY, frame.currentSectionZ, frame.width)
				.putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
				.putIVec4(dimensionEpoch.get(), frame.frameIndex, 0, if (frame.hollowGlass) 1 else 0)
				.putVec4(frame.skyColor.x, frame.skyColor.y, frame.skyColor.z, frame.accelMaxDistance / 16f)
				.putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, 0f)
				.putVec4(
					frame.skylight.sunDirection.x,
					frame.skylight.sunDirection.y,
					frame.skylight.sunDirection.z,
					0f,
				)
				.putVec4(
					frame.skylight.sunIntensity,
					frame.skylight.moonIntensity,
					frame.skylight.diskAngularRadiusRadians,
					frame.sunSkylightThreshold.toFloat(),
				)
				.putIVec4(1, 0, 0, 0)
				.get()
			buffer.put(settings).flip()
		}
		return buffer
	}

	private fun recordRenderInputBarrier(commandBuffer: org.lwjgl.vulkan.VkCommandBuffer) {
		MemoryStack.stackPush().use { stack ->
			val barrier = org.lwjgl.vulkan.VkMemoryBarrier.calloc(1, stack)
			barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
				.srcAccessMask(VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT or VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
				.dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
			VK10.vkCmdPipelineBarrier(
				commandBuffer,
				VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null,
			)
		}
	}

	private fun recordComputeBarrier(commandBuffer: org.lwjgl.vulkan.VkCommandBuffer) {
		MemoryStack.stackPush().use { stack ->
			val barrier = org.lwjgl.vulkan.VkMemoryBarrier.calloc(1, stack)
			barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
				.srcAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
				.dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
			VK10.vkCmdPipelineBarrier(
				commandBuffer, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null,
			)
		}
	}


	override fun close() = closeResources()

	private fun createPipeline(context: VulkanContext, shader: String) = HardwareRayPipeline(
		context = context,
		shaderResource = shader,
		descriptorCount = HardwareGiverTakerGiLayout.DESCRIPTOR_COUNT,
		tlasBinding = 5,
		geometryTableBinding = 7,
		extraStorageBufferBindings = HardwareGiverTakerGiLayout.STORAGE_BINDINGS,
	)

	private fun closeResources() {
		context?.waitForDeviceIdle()
		giverPipeline?.close(); giverPipeline = null
		sunGiverPipeline?.close(); sunGiverPipeline = null
		takerPipeline?.close(); takerPipeline = null
		resolvePipeline?.close(); resolvePipeline = null
		maintenancePipeline?.close(); maintenancePipeline = null
		takerOutput?.close(); takerOutput = null
		settingsScratch?.let { org.lwjgl.system.MemoryUtil.memFree(it) }
		settingsScratch = null
		state?.close(); state = null
		context = null
		observedAccelerationEpoch = -1L
	}
}

/** std430 layout shared by giver/taker storage and shaders. */
internal object HardwareGiverTakerGiLayout {
	const val PRIMARY_CAPACITY = 4_096
	const val SOURCE_STRIDE_BYTES = 64
	const val CONTROL_DEBUG_BYTES = 128
	const val PRIMARY_PROBE_COUNT = 8
	const val ACCUMULATION_STRIDE_BYTES = 16
	const val ACCUMULATION_BINDING = 19
	const val SOURCE_CHANGES_BINDING = 20
	const val PRIMARY_OPTICAL_BINDING = 21
	const val SECTION_HASH_BINDING = 22
	const val DESCRIPTOR_COUNT = SECTION_HASH_BINDING + 1
	const val SOURCE_CHANGE_STRIDE_BYTES = 16
	const val SOURCE_CHANGE_HEADER_BYTES = 16
	const val PRIMARY_TABLE_BYTES: Long = PRIMARY_CAPACITY.toLong() * SOURCE_STRIDE_BYTES
	const val SOURCE_CHANGE_BUFFER_BYTES: Long = SOURCE_CHANGE_HEADER_BYTES.toLong() +
		GIVER_TAKER_SOURCE_CHANGE_CAPACITY.toLong() * SOURCE_CHANGE_STRIDE_BYTES

	const val SOURCE_SECTION_KEY_OFFSET = 0
	const val SOURCE_TRIANGLE_KEY_OFFSET = 16
	const val SOURCE_GEOMETRY_INFO_OFFSET = 32
	const val SOURCE_RADIANCE_OFFSET = 48

	const val PRIMARY_READ_BINDING = 14
	const val PRIMARY_WRITE_BINDING = 15
	const val RESERVED_STORAGE_BINDING_0 = 16
	const val RESERVED_STORAGE_BINDING_1 = 17
	const val CONTROL_DEBUG_BINDING = 18
	val STORAGE_BINDINGS = setOf(
		PRIMARY_READ_BINDING, PRIMARY_WRITE_BINDING,
		RESERVED_STORAGE_BINDING_0, RESERVED_STORAGE_BINDING_1,
		CONTROL_DEBUG_BINDING, ACCUMULATION_BINDING, SOURCE_CHANGES_BINDING, SECTION_HASH_BINDING,
	)

	const val STATE_EMPTY = 0
	const val STATE_WRITING = 1
	const val STATE_VALID = 2

	fun accumulationBytes(width: Int, height: Int): Long {
		require(width > 0 && height > 0) { "accumulation dimensions must be positive" }
		return width.toLong() * height.toLong() * ACCUMULATION_STRIDE_BYTES
	}
}

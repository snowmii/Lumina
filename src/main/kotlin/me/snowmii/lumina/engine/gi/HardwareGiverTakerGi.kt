package me.snowmii.lumina.engine.gi

import com.mojang.blaze3d.buffers.Std140Builder
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.CompletionRing
import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.requireBinding
import me.snowmii.vklib.api.ImageBinding
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextListeners
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.ArrayList
import java.util.HashMap
import java.util.concurrent.atomic.AtomicInteger

/** Giver/taker transport owner and final Lumina GI renderer. */
object HardwareGiverTakerGi : AutoCloseable {

    private val logger = LoggerFactory.getLogger("lumina-giver-taker-gi")
    @Volatile private var context: VulkanContext? = null
    @Volatile private var state: HardwareGiverTakerGiState? = null
    private var sunGiverPipeline: HardwareRayPipeline? = null
    private var takerPipeline: HardwareRayPipeline? = null
    private var takerOutput: HardwareRayOutput? = null
    private var takerHitDistanceOutput: HardwareRayOutput? = null
    private var guideOutputs: Map<Int, HardwareRayOutput> = emptyMap()
    private var observedAccelerationEpoch = -1L
    private val dimensionEpoch = AtomicInteger()
    private var settingsScratch: ByteBuffer? = null
    private var descriptorRing = CompletionRing(HardwareRayPipeline.SETTINGS_RING)
    private val extraTexturesList = ArrayList<ImageBinding>(11).apply {
        repeat(11) { add(ImageBinding(0, 0, 0)) }
    }
    private val extraStorageMap = HashMap<Int, StorageBufferBinding>(8)

    init {
        VulkanContextListeners.onRegistered { registered ->
            runCatching {
                closeResources()
                dimensionEpoch.incrementAndGet()
                context = registered
                MemoryStack.stackPush().use { stack ->
                    val props = VkPhysicalDeviceProperties.calloc(stack)
                    VK10.vkGetPhysicalDeviceProperties(registered.requireVkPhysicalDevice(), props)
                    val maxAttachments = props.limits().maxColorAttachments()
                    if (maxAttachments < 8) {
                        logger.warn("Device maxColorAttachments ($maxAttachments) < 8; G-buffer geometric normal target unsupported")
                    }
                }
                descriptorRing = CompletionRing(HardwareRayPipeline.SETTINGS_RING)
                state = HardwareGiverTakerGiState(registered)
                sunGiverPipeline = createPipeline(registered, "assets/lumina/shaders/sun_giver_gi_hw.spv")
                takerPipeline = createPipeline(registered, "assets/lumina/shaders/taker_gi_hw.spv")
                takerOutput = HardwareRayOutput(registered)
                takerHitDistanceOutput = HardwareRayOutput(registered)
                guideOutputs = HardwareGiverTakerGiLayout.STORAGE_IMAGE_BINDINGS.associateWith { HardwareRayOutput(registered) }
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

    /** One command buffer: taker, copy. */
    fun render(frame: GiverTakerFrame): Boolean {
        if (System.getenv("LUMINA_DISABLE_HW_GI_DISPATCH") == "1") return false
        if (!HardwareRaySupport.available() || frame.width <= 0 || frame.height <= 0) return false
        val activeContext = context ?: return false
        val activeState = state ?: return false
        val taker = takerPipeline ?: return false
        val output = takerOutput ?: return false
        val accelerationEpoch = HardwareRayAcceleration.invalidationEpoch()
        if (observedAccelerationEpoch != accelerationEpoch) {
            observedAccelerationEpoch = accelerationEpoch
            invalidate()
        }
        val descriptorSlot = descriptorRing.acquire(activeContext.completedToken()) ?: return false
        val accelerationBindings = HardwareRayAcceleration.bindingsFor(activeContext) ?: return false
        return try {
            runCatching {
                val commandBuffer = activeContext.allocateRecordingCommandBuffer()
                val storageOutput = output.ensure(frame.width, frame.height)
                output.transitionLayoutIfNeeded(commandBuffer)
                val hitDistanceTarget = frame.hitDistanceOutput
                val storageHitDistance = if (hitDistanceTarget != null) {
                    val hdo = takerHitDistanceOutput ?: HardwareRayOutput(activeContext).also { takerHitDistanceOutput = it }
                    val binding = hdo.ensure(frame.width, frame.height)
                    hdo.transitionLayoutIfNeeded(commandBuffer)
                    binding
                } else null
                val storageGuides = guideOutputs.mapValues { (_, guide) ->
                    guide.ensure(frame.width, frame.height).also { guide.transitionLayoutIfNeeded(commandBuffer) }
                }
                recordRenderInputBarrier(commandBuffer)
                val tlas = accelerationBindings.tlasHandle
                if (tlas == 0L) {
                    val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
                    descriptorRing.markUsed(descriptorSlot, token)
                    accelerationBindings.markSubmitted(token)
                    return@runCatching false
                }

                activeState.clearAccumulation(commandBuffer, frame.width, frame.height)

                val settings = buildSettings(frame)

                val sunGiver = sunGiverPipeline
                if (sunGiver != null && frame.skylight.sunIntensity > 1.0e-6f) {
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GIVER).use {
                        sunGiver.writeSettings(settings, descriptorSlot)
                        updateBindings(sunGiver, frame, storageOutput, null, accelerationBindings, activeState, storageGuides)
                        sunGiver.dispatch(commandBuffer, frame.width, frame.height)
                        recordComputeBarrier(commandBuffer)
                    }
                }

                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_TAKER).use {
                    taker.writeSettings(settings, descriptorSlot)
                    updateBindings(taker, frame, storageOutput, storageHitDistance, accelerationBindings, activeState, storageGuides)
                    taker.dispatch(commandBuffer, frame.width, frame.height)
                    guideOutputs.values.forEach { it.barrierComputeToTransfer(commandBuffer) }
                    output.barrierComputeToTransfer(commandBuffer)
                    if (storageHitDistance != null) {
                        takerHitDistanceOutput?.barrierComputeToTransfer(commandBuffer)
                    }
                }

                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_COPY).use {
                    // Copy only after every taker has finished reading the original raster guides.
                    guideOutputs.getValue(HardwareGiverTakerGiLayout.NORMAL_OUTPUT_BINDING)
                        .copyTo(commandBuffer, requireBinding(frame.normal))
                    guideOutputs.getValue(HardwareGiverTakerGiLayout.DIFFUSE_OUTPUT_BINDING)
                        .copyTo(commandBuffer, requireBinding(frame.albedo))
                    guideOutputs.getValue(HardwareGiverTakerGiLayout.SPECULAR_OUTPUT_BINDING)
                        .copyTo(commandBuffer, requireBinding(frame.specularAlbedo))
                    output.copyTo(commandBuffer, requireBinding(frame.output))
                    if (hitDistanceTarget != null) {
                        takerHitDistanceOutput?.copyTo(commandBuffer, requireBinding(hitDistanceTarget))
                    }
                }
                val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
                descriptorRing.markUsed(descriptorSlot, token)
                accelerationBindings.markSubmitted(token)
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
        storageOutput: ImageBinding,
        storageHitDistance: ImageBinding? = null,
        accelerationBindings: HardwareRayAcceleration.Bindings,
        activeState: HardwareGiverTakerGiState,
        storageGuides: Map<Int, ImageBinding>,
    ) {
        extraTexturesList[0] = requireBinding(frame.blockAtlas)
        extraTexturesList[1] = requireBinding(frame.position)
        extraTexturesList[2] = requireBinding(frame.specularAlbedo)
        extraTexturesList[3] = requireBinding(frame.materialNormalAo)
        extraTexturesList[4] = requireBinding(frame.materialSpecularRoughness)
        extraTexturesList[5] = requireBinding(frame.materialProperties)
        extraTexturesList[6] = requireBinding(frame.primaryMaterial)
        extraTexturesList[7] = requireBinding(frame.primaryOptical)
        extraTexturesList[8] = requireBinding(frame.geometricNormal)
        extraTexturesList[9] = requireBinding(frame.sceneColor)
        extraTexturesList[10] = requireBinding(frame.sceneDepth)

        val ach = activeState.accumulationHandle(frame.width, frame.height)
        extraStorageMap[HardwareGiverTakerGiLayout.ACCUMULATION_BINDING] = StorageBufferBinding(ach)

        pipeline.updateFrameBindings(
            requireBinding(frame.albedo), requireBinding(frame.normal), storageOutput,
            hitDistanceOutput = storageHitDistance,
            accelerationBindings.tlasHandle,
            accelerationBindings.geometryTableHandle,
            accelerationBindings.geometryTableOffset,
            accelerationBindings.geometryTableSize,
            extraTextures = extraTexturesList,
            extraStorageBuffers = extraStorageMap,
            extraStorageImages = storageGuides,
        )
    }

    private fun buildSettings(frame: GiverTakerFrame): ByteBuffer {
        val buffer = settingsScratch?.clear()
            ?: MemoryUtil.memAlloc(HardwareRayPipeline.SETTINGS_SIZE).also { settingsScratch = it }
        MemoryStack.stackPush().use { stack ->
            val settings = Std140Builder.onStack(stack, HardwareRayPipeline.SETTINGS_SIZE)
                .putVec4(
                    frame.accelMaxDistance.coerceAtLeast(0.001f),
                    frame.takerMaxBounces.coerceIn(1, 8).toFloat(),
                    frame.giverMaxBounces.coerceIn(1, 8).toFloat(),
                    0f,
                )
                .putMat4f(frame.viewToWorld)
                .putMat4f(frame.projection)
                .putIVec4(frame.currentSectionX, frame.currentSectionY, frame.currentSectionZ, frame.width)
                .putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
                .putIVec4(dimensionEpoch.get(), frame.frameIndex, if (frame.giverEnabled) 1 else 0, if (frame.hollowGlass) 1 else 0)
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
                .get()
            buffer.put(settings).flip()
        }
        return buffer
    }

    private fun recordRenderInputBarrier(commandBuffer: VkCommandBuffer) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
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

    private fun recordComputeBarrier(commandBuffer: VkCommandBuffer) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, barrier, null, null,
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
        sunGiverPipeline?.close()
        sunGiverPipeline = null
        takerPipeline?.close()
        takerPipeline = null
        takerOutput?.close()
        takerOutput = null
        takerHitDistanceOutput?.close()
        takerHitDistanceOutput = null
        guideOutputs.values.forEach { it.close() }
        guideOutputs = emptyMap()
        settingsScratch?.let { MemoryUtil.memFree(it) }
        settingsScratch = null
        state?.close()
        state = null
        context = null
        observedAccelerationEpoch = -1L
    }
}

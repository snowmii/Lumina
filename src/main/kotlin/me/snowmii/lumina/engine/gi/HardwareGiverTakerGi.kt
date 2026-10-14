package me.snowmii.lumina.engine.gi

import com.mojang.blaze3d.buffers.Std140Builder
import me.snowmii.lumina.DLSSIntegration
import me.snowmii.lumina.GpuCaptureSettings
import me.snowmii.lumina.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.CompletionRing
import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.requireBinding
import me.snowmii.lumina.engine.exposure.ExposureMeter
import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.vklib.api.ImageBinding
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextListeners
import org.joml.Matrix4f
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
    // Diagnostic capture override; ordinary gameplay always advances the sampling sequence.
    private val profileSeed: Int? = if (System.getProperty("lumina.profile.directory") != null)
        Integer.getInteger("lumina.profile.seed") else null
    @Volatile private var context: VulkanContext? = null
    @Volatile private var state: HardwareGiverTakerGiState? = null
    private var reflectionPipeline: HardwareRayPipeline? = null
    private var reflectionOutput: HardwareRayOutput? = null
    private var resolvePipeline: HardwareRayPipeline? = null
    private var lightLearnPipeline: HardwareRayPipeline? = null
    private var takerPipeline: HardwareRayPipeline? = null
    private var takerProfilePipeline: HardwareRayPipeline? = null
    private var takerProfiler: TakerProfiler? = null
    private var exposureMeter: ExposureMeter? = null
    private var radianceReadback: RadianceReadback? = null
    private var takerOutput: HardwareRayOutput? = null
    private var takerHitDistanceOutput: HardwareRayOutput? = null
    private var guideOutputs: Map<Int, HardwareRayOutput> = emptyMap()
    var lastDirectGuides: Any? = null
        private set
    private val dimensionEpoch = AtomicInteger()
    private var settingsScratch: ByteBuffer? = null
    private var descriptorRing = CompletionRing(HardwareRayPipeline.SETTINGS_RING)
    val deferredFrames: Long get() = descriptorRing.deferrals
    private val extraTexturesList = ArrayList<ImageBinding>(9).apply {
        repeat(9) { add(ImageBinding(0, 0, 0)) }
    }
    private val extraStorageMap = HashMap<Int, StorageBufferBinding>(8)
    private val storageGuidesMap = HashMap<Int, ImageBinding>(8)
    private val IDENTITY_MATRIX = Matrix4f()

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
                reflectionPipeline = createPipeline(registered, "assets/lumina/shaders/reflection_gi_hw.spv")
                reflectionOutput = HardwareRayOutput(registered)
                resolvePipeline = createPipeline(registered, "assets/lumina/shaders/resolve_gi_hw.spv")
                lightLearnPipeline = createPipeline(registered, "assets/lumina/shaders/light_learn_hw.spv")
                takerPipeline = createPipeline(registered, "assets/lumina/shaders/taker_gi_hw.spv")
                // Match the opt-in device feature request in LuminaVkBootstrap.
                takerProfilePipeline = if (java.lang.Boolean.getBoolean("lumina.profile.taker")) {
                    runCatching {
                        createProfilePipeline(registered, "assets/lumina/shaders/taker_gi_profile.spv")
                    }.onFailure {
                        logger.warn("Taker profile pipeline unavailable (shader clock may not be supported)", it)
                    }.getOrNull()
                } else null
                takerProfiler = TakerProfiler(registered)
                exposureMeter = ExposureMeter(registered)
                radianceReadback = RadianceReadback(registered)
                LuminaExposure.reset()
                takerOutput = HardwareRayOutput(registered)
                takerHitDistanceOutput = null
                guideOutputs = mapOf(
                    HardwareGiverTakerGiLayout.NORMAL_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
                    HardwareGiverTakerGiLayout.DIFFUSE_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
                    HardwareGiverTakerGiLayout.SPECULAR_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
                    HardwareGiverTakerGiLayout.DEPTH_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R32_SFLOAT),
                    HardwareGiverTakerGiLayout.SPECULAR_MOTION_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16_SFLOAT),
                )
            }.onFailure {
                runCatching { closeResources() }
                logger.warn("Giver/taker GI storage init failed", it)
            }
        }
    }

    fun install() = Unit

    fun pollExposure() { exposureMeter?.poll() }

    /** Latest resolved radiance and guide validity (reference tool), see [RadianceReadback.poll]. */
    internal fun pollRadiance(): Pair<RadianceReadback.Frame, Pair<Int, Int>>? {
        val readback = radianceReadback ?: return null
        return readback.poll()?.let { it to readback.size() }
    }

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
        val resolve = resolvePipeline ?: return false
        val lightLearn = lightLearnPipeline ?: return false
        val reflection = reflectionPipeline ?: return false
        val reflectionTarget = reflectionOutput ?: return false
        val output = takerOutput ?: return false
        val descriptorSlot = descriptorRing.acquire(activeContext.completedToken()) ?: return false
        val accelerationBindings = HardwareRayAcceleration.bindingsFor(activeContext) ?: return false
        return try {
            if (frame.anchorVersion != accelerationBindings.anchorVersion) return false
            runCatching {
                val commandBuffer = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_COMMAND).use {
                    activeContext.allocateRecordingCommandBuffer()
                }
                val storageReflection = reflectionTarget.ensure(frame.width, frame.height)
                reflectionTarget.transitionLayoutIfNeeded(commandBuffer)
                val storageOutput = output.ensure(frame.width, frame.height)
                output.transitionLayoutIfNeeded(commandBuffer)
                val storageHitDistance = if (frame.specularReprojection != null && !guideOutputs.containsKey(HardwareGiverTakerGiLayout.SPECULAR_MOTION_OUTPUT_BINDING)) {
                    val hdo = takerHitDistanceOutput ?: HardwareRayOutput(activeContext).also { takerHitDistanceOutput = it }
                    val binding = hdo.ensure(frame.width, frame.height)
                    hdo.transitionLayoutIfNeeded(commandBuffer)
                    binding
                } else null
                storageGuidesMap.clear()
                for ((bindingId, guide) in guideOutputs) {
                    // Missing reprojection for one frame must not destroy/recreate every full-size guide.
                    val binding = if (frame.specularReprojection != null) guide.ensure(frame.width, frame.height)
                        else guide.bindingOrCreateDummy()
                    guide.transitionLayoutIfNeeded(commandBuffer)
                    storageGuidesMap[bindingId] = binding
                }
                val storageGuides = storageGuidesMap
                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_INPUT).use {
                    recordRenderInputBarrier(commandBuffer)
                }
                val tlas = accelerationBindings.tlasHandle
                if (tlas == 0L) {
                    val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
                    descriptorRing.markUsed(descriptorSlot, token)
                    accelerationBindings.markSubmitted(token)
                    return@runCatching false
                }

                if (LuminaFrameProfiler.isCapturing()) {
                    LuminaFrameProfiler.recordSettings(
                        GpuCaptureSettings(
                            width = frame.width,
                            height = frame.height,
                            bounces = frame.takerMaxBounces,
                            sunRayBounces = frame.takerMaxBounces,
                            samplesPerPixel = frame.takerSamplesPerPixel,
                            pbrDepthMultiplier = frame.pbrDepthMultiplier,
                            maxDistance = frame.accelMaxDistance,
                            rrGuides = frame.specularReprojection != null,
                            halfResolutionBounces = frame.halfResolutionBounces,
                            checkerboard = frame.useCheckerboard,
                            fixedSeed = profileSeed,
                        )
                    )
                }

                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_DISPATCH_RECORD).use {
                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GI).use {
                    val settings = buildSettings(frame)
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_SKY_CACHE).use {
                        extraStorageMap[HardwareGiverTakerGiLayout.SKY_CACHE_BINDING] = StorageBufferBinding(
                            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_SKY_CPU).use {
                                activeState.skyCache.prepare(commandBuffer, descriptorSlot, frame.skylight)
                            },
                        )
                    }

                    val albedoBinding = requireBinding(frame.albedo)
                    val normalBinding = requireBinding(frame.normal)
                    prepareFrameBindings(frame, activeState, commandBuffer, descriptorSlot)
                    reflection.writeSettings(settings, descriptorSlot)
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_REFLECTION).use {
                        updateBindings(reflection, albedoBinding, normalBinding, storageReflection, null, accelerationBindings, storageGuides)
                        reflection.dispatch(commandBuffer, frame.width, frame.height)
                    }
                    // Reflection publishes shared guides consumed by taker; preserve ordering.
                    recordComputeBarrier(commandBuffer)

                    val profiler = takerProfiler
                    val profilePipeline = takerProfilePipeline
                    val profileBuffer = if (profilePipeline != null) {
                        profiler?.prepare(commandBuffer, frame.width, frame.height, frame.frameIndex)
                    } else null

                    val activeTaker = if (profileBuffer != null && profilePipeline != null) profilePipeline else taker
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_TAKER).use {
                        activeTaker.useSettingsOf(reflection)
                        activeTaker.specialization = lightFlags(frame)
                        updateBindings(activeTaker, albedoBinding, normalBinding, storageOutput, storageHitDistance, accelerationBindings, storageGuides, profileBuffer)
                        activeTaker.dispatch(commandBuffer, frame.width, frame.height)
                    }
                    if (profileBuffer != null) {
                        profiler?.finish(commandBuffer)
                    }

                    recordComputeBarrier(commandBuffer)

                    if (frame.learnedLightScene != null) {
                        // Fold this frame's NEE training into the light lists the next frame samples.
                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_LIGHT_LEARN).use {
                            val lights = activeState.learnedLights
                            lightLearn.useSettingsOf(reflection)
                            updateBindings(lightLearn, albedoBinding, normalBinding, storageOutput, storageReflection, accelerationBindings, storageGuides)
                            lightLearn.dispatch(commandBuffer, lights.tilesX(frame.width), lights.tilesY(frame.height))
                            if (frame.frameIndex % LearnedLights.CELL_RESOLVE_INTERVAL == 0 || LuminaConfig.worldPrimaryLists) {
                                lightLearn.dispatchGroups(commandBuffer, LearnedLights.CELL_CAPACITY / 64, 1, phase = 1)
                            }
                        }
                    }

                    // Final lighting store also composites reflection, including full-rate night frames.
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_RESOLVE).use {
                        resolve.useSettingsOf(reflection)
                        updateBindings(resolve, albedoBinding, normalBinding, storageOutput, storageReflection, accelerationBindings, storageGuides)
                        if (!frame.halfResolutionBounces) {
                            resolve.dispatch(commandBuffer, frame.width, frame.height)
                        }
                        if (frame.useCheckerboard) recordComputeBarrier(commandBuffer)
                        if (frame.useCheckerboard || frame.halfResolutionBounces) {
                            resolve.dispatch(commandBuffer, frame.width, frame.height, phase = 1)
                        }
                        recordComputeBarrier(commandBuffer)
                    }

                    if (me.snowmii.lumina.ReferenceScenario.wantsRadiance()) {
                        // Color first, then the RGBA16F RR guides when they are written this frame.
                        val guides = if (frame.specularReprojection != null) listOfNotNull(
                            storageGuides[HardwareGiverTakerGiLayout.NORMAL_OUTPUT_BINDING],
                            storageGuides[HardwareGiverTakerGiLayout.DIFFUSE_OUTPUT_BINDING],
                            storageGuides[HardwareGiverTakerGiLayout.SPECULAR_OUTPUT_BINDING],
                        ) else emptyList()
                        radianceReadback?.record(commandBuffer, listOf(storageOutput) + guides, frame.width, frame.height)
                    }

                    // Meter only after all lighting/reconstruction passes have finished.
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_EXPOSURE).use {
                        exposureMeter?.record(commandBuffer, albedoBinding, normalBinding,
                            storageOutput)
                    }

                    if (frame.specularReprojection != null) {
                        val biasCurrentColor = LuminaFrameProfiler.gpu(commandBuffer,
                            LuminaFrameProfiler.Zone.GPU_RR_DISOCCLUSION).use {
                            activeState.rrDisocclusion.record(commandBuffer, frame,
                                storageGuides.getValue(HardwareGiverTakerGiLayout.DEPTH_OUTPUT_BINDING),
                                storageGuides.getValue(HardwareGiverTakerGiLayout.DIFFUSE_OUTPUT_BINDING),
                                requireBinding(frame.primaryOptical), descriptorSlot)
                        }
                        lastDirectGuides = me.snowmii.dlss.api.RayReconstructionGuides(
                            noisyColor = storageOutput,
                            diffuseAlbedo = storageGuides.getValue(HardwareGiverTakerGiLayout.DIFFUSE_OUTPUT_BINDING),
                            specularAlbedo = storageGuides.getValue(HardwareGiverTakerGiLayout.SPECULAR_OUTPUT_BINDING),
                            normalRoughness = storageGuides.getValue(HardwareGiverTakerGiLayout.NORMAL_OUTPUT_BINDING),
                            specularHitDistance = storageHitDistance ?: ImageBinding(0L, 0L, 0),
                            resetHistory = false,
                            depth = storageGuides.getValue(HardwareGiverTakerGiLayout.DEPTH_OUTPUT_BINDING),
                            specularMotion = storageGuides.getValue(HardwareGiverTakerGiLayout.SPECULAR_MOTION_OUTPUT_BINDING),
                            biasCurrentColor = biasCurrentColor,
                        )
                    } else {
                        activeState.rrDisocclusion.invalidate()
                        lastDirectGuides = null
                    }

                    if (shouldCopyOutputToEngine(frame)) {
                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_COPY).use {
                            val copies = ArrayList<Pair<HardwareRayOutput, ImageBinding>>()
                            copies += output to requireBinding(frame.output)
                            HardwareRayOutput.copyAll(commandBuffer, copies)
                        }
                    }
                }
                }
                val token = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_SUBMIT).use {
                    activeContext.enqueueOnEngineEncoder(commandBuffer)
                }
                descriptorRing.markUsed(descriptorSlot, token)
                accelerationBindings.markSubmitted(token)
                activeState.rrDisocclusion.submitted(token)
                takerProfiler?.submitted(token)
                exposureMeter?.submitted(token)
                radianceReadback?.submitted(token)
                true
            }.onFailure { error ->
                activeState.invalidate()
                logger.warn("Hardware giver/taker transport failed", error)
            }.getOrDefault(false)
        } finally {
            accelerationBindings.close()
        }
    }

    /** lightParams.x, also the taker's specialization constant (it compiles out the paths that are off). */
    private fun lightFlags(frame: GiverTakerFrame): Int =
        (if (frame.learnedLightScene != null) learnedLightFlags(frame) else 0) or
            (me.snowmii.lumina.ReferenceScenario.lightDebugFlags and 2048) // LL_DEBUG_MARK_INVALID also with learned lights off

    /** lightParams.x, see learned_lights.glsl LL_FLAG_* / learned_lights_data.glsl LL_DEBUG_*. */
    private fun learnedLightFlags(frame: GiverTakerFrame): Int = 1 or
        (if (frame.oneRayBounces) 2 else 0) or
        (if (LuminaConfig.learnedCellLists) 0 else 16) or
        (if (LuminaConfig.neeFirstContinuation) 128 else 0) or
        (if (LuminaConfig.worldPrimaryLists) 32768 else 0) or
        (if (LuminaConfig.surfaceNee) 65536 else 0) or
        ((LuminaConfig.neeCandidates.coerceIn(1, 8) - 1) shl 17) or
        (LuminaConfig.surfaceNeeDepth shl 20) or
        me.snowmii.lumina.ReferenceScenario.lightDebugFlags

    /** lightParams.w knob fields, layout in learned_lights.glsl. */
    private fun learnedLightKnobs(): Int {
        fun percent(value: Int) = (value.coerceIn(0, 100) * 255 + 50) / 100
        return percent(LuminaConfig.learnedListShare) or
            (percent(LuminaConfig.learnedSunShare) shl 8) or
            (LuminaConfig.learnedLightDepth.coerceIn(0, 15) shl 16) or
            (LuminaConfig.sharedLightPick.coerceIn(0, 3) shl 20) or
            (percent(LuminaConfig.oneRayContinue) shl 24)
    }

    private fun prepareFrameBindings(
        frame: GiverTakerFrame, activeState: HardwareGiverTakerGiState, commandBuffer: VkCommandBuffer, slot: Int,
    ) {
        extraTexturesList[0] = requireBinding(frame.blockAtlas)
        extraTexturesList[1] = requireBinding(frame.position)
        extraTexturesList[2] = requireBinding(frame.specularAlbedo)
        extraTexturesList[3] = requireBinding(frame.materialAtlas)
        extraTexturesList[4] = requireBinding(frame.primaryMaterial)
        extraTexturesList[5] = requireBinding(frame.primaryOptical)
        extraTexturesList[6] = requireBinding(frame.geometricNormal)
        extraTexturesList[7] = requireBinding(frame.sceneColor)
        extraTexturesList[8] = requireBinding(frame.sceneDepth)
        val lightScene = frame.learnedLightScene
        extraStorageMap[HardwareGiverTakerGiLayout.LEARNED_LIGHTS_BINDING] = StorageBufferBinding(
            if (lightScene != null) activeState.learnedLights.prepare(commandBuffer, slot, frame, lightScene)
            else activeState.takerBuffers.dummyHandle()
        )
        extraStorageMap[HardwareGiverTakerGiLayout.ACCUMULATION_BINDING] =
            StorageBufferBinding(activeState.takerBuffers.primarySunHandle(frame))
        extraStorageMap[HardwareGiverTakerGiLayout.LATER_BOUNCE_BINDING] =
            StorageBufferBinding(activeState.takerBuffers.takerWavefrontHandle(frame))
    }

    private fun updateBindings(
        pipeline: HardwareRayPipeline,
        albedo: ImageBinding,
        normal: ImageBinding,
        storageOutput: ImageBinding,
        storageHitDistance: ImageBinding? = null,
        accelerationBindings: HardwareRayAcceleration.Bindings,
        storageGuides: Map<Int, ImageBinding>,
        profileBufferHandle: Long? = null,
    ) {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_BINDINGS).use {
            if (profileBufferHandle != null) {
                extraStorageMap[HardwareGiverTakerGiLayout.TAKER_PROFILE_BINDING] = StorageBufferBinding(profileBufferHandle)
            } else {
                extraStorageMap[HardwareGiverTakerGiLayout.TAKER_PROFILE_BINDING] =
                    StorageBufferBinding(requireNotNull(state).takerBuffers.dummyHandle())
            }

            pipeline.updateFrameBindings(
                albedo, normal, storageOutput,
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
    }

    private fun buildSettings(frame: GiverTakerFrame): ByteBuffer {
        // Raster positions and mc-dlss reprojection are camera-relative. Both surface and eye
        // receive the same anchor offset; subtracting the eye before clip projection cancels
        // that offset, so an anchor transition does not invalidate or translate clip history.
        val buffer = settingsScratch?.clear()
            ?: MemoryUtil.memAlloc(HardwareRayPipeline.SETTINGS_SIZE).also { settingsScratch = it }
        MemoryStack.stackPush().use { stack ->
            val settings = Std140Builder.onStack(stack, HardwareRayPipeline.SETTINGS_SIZE)
                .putVec4(
                    frame.accelMaxDistance.coerceAtLeast(0.001f),
                    frame.takerMaxBounces.coerceIn(1, 8).toFloat(),
                    0f, // Reserved former sunlight-bounce limit.
                    frame.transparentIor,
                )
                .putMat4f(frame.viewToWorld)
                .putMat4f(frame.projection)
                .putIVec4(frame.currentSectionX, frame.currentSectionY, frame.currentSectionZ, frame.width)
                .putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
                .putIVec4(
                    if (frame.specularReprojection != null) 1 else 0, profileSeed ?: frame.frameIndex,
                    (if (frame.useCheckerboard) 1 else 0) or
                        (if (frame.halfResolutionBounces) 4 else 0) or (if (frame.russianRoulette) 8 else 0),
                    0,
                )
                .putVec4(frame.skyColor.x, frame.skyColor.y, frame.skyColor.z, frame.accelMaxDistance / 16f)
                .putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, frame.pbrDepthMultiplier)
                .putVec4(
                    frame.skylight.sunDirection.x,
                    frame.skylight.sunDirection.y,
                    frame.skylight.sunDirection.z,
                    frame.takerSamplesPerPixel.toFloat(),
                )
                .putVec4(
                    frame.skylight.sunIntensity,
                    frame.skylight.moonIntensity,
                    frame.skylight.diskAngularRadiusRadians,
                    // Firefly cap (luminaFireflyFilter): strength x metered scene luminance; 0 = off.
                    LuminaConfig.fireflyFilter * me.snowmii.lumina.engine.exposure.LuminaExposure.sceneLuminance,
                )
                .putMat4f(frame.specularReprojection ?: IDENTITY_MATRIX)
                .putIVec4(
                    lightFlags(frame),
                    (frame.width + LearnedLights.TILE_SIZE - 1) / LearnedLights.TILE_SIZE,
                    me.snowmii.lumina.engine.exposure.LuminaExposure.sceneLuminance.toRawBits(),
                    learnedLightKnobs(),
                )
                .get()
            buffer.put(settings).flip()
        }
        return buffer
    }

    private fun shouldCopyOutputToEngine(frame: GiverTakerFrame): Boolean {
        if (!me.snowmii.lumina.Lumina.mcDlssLoaded) return true
        return DLSSIntegration.shouldCopyOutputToEngine(frame)
    }

    private fun recordRenderInputBarrier(commandBuffer: VkCommandBuffer) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(
                    VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                        or VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                        or VK10.VK_ACCESS_TRANSFER_WRITE_BIT
                        or VK10.VK_ACCESS_SHADER_READ_BIT
                        or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                )
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, barrier, null, null,
            )
        }
    }

    private fun recordComputeBarrier(commandBuffer: VkCommandBuffer) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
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

    private fun createProfilePipeline(context: VulkanContext, shader: String) = HardwareRayPipeline(
        context = context,
        shaderResource = shader,
        descriptorCount = HardwareGiverTakerGiLayout.PROFILE_DESCRIPTOR_COUNT,
        tlasBinding = 5,
        geometryTableBinding = 7,
        extraStorageBufferBindings = HardwareGiverTakerGiLayout.PROFILE_STORAGE_BINDINGS,
    )

    private fun closeResources() {
        context?.waitForDeviceIdle()
        reflectionPipeline?.close()
        reflectionPipeline = null
        reflectionOutput?.close()
        reflectionOutput = null
        resolvePipeline?.close()
        resolvePipeline = null
        lightLearnPipeline?.close()
        lightLearnPipeline = null
        takerPipeline?.close()
        takerPipeline = null
        takerProfilePipeline?.close()
        takerProfilePipeline = null
        takerProfiler?.close()
        takerProfiler = null
        exposureMeter?.close()
        exposureMeter = null
        radianceReadback?.close()
        radianceReadback = null
        takerOutput?.close()
        takerOutput = null
        takerHitDistanceOutput?.close()
        takerHitDistanceOutput = null
        guideOutputs.values.forEach { it.close() }
        guideOutputs = emptyMap()
        lastDirectGuides = null
        settingsScratch?.let { MemoryUtil.memFree(it) }
        settingsScratch = null
        state?.close()
        state = null
        context = null
    }
}

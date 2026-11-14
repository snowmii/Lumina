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
import me.snowmii.lumina.toDlss
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanContextListeners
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

/** Taker specialization bit: the RR guide pass after the path pass (atMode bit 4). */
private const val GUIDE_PASS = 16
/** Taker specialization bit: the NEE-AT pass over the path pass's stored requests (atMode bit 5). */
private const val NEE_PASS = 32
/** Taker specialization bit: the glass-shadow pass over the connections the NEE pass queued (atMode bit 6). */
private const val GLASS_PASS = 64

/** Primary-surface BSDF transport, NEE-AT and reference accumulation. */
object HardwareGiverTakerGi : AutoCloseable {

    private val logger = LoggerFactory.getLogger("lumina-giver-taker-gi")
    // Diagnostic capture override; ordinary gameplay always advances the sampling sequence.
    private val profileSeed: Int? = if (System.getProperty("lumina.profile.directory") != null)
        Integer.getInteger("lumina.profile.seed") else null
    @Volatile private var context: VulkanContext? = null
    @Volatile private var state: HardwareGiverTakerGiState? = null
    private var neeAtPreparePipeline: HardwareRayPipeline? = null
    private var environmentPipeline: HardwareRayPipeline? = null
    private var skyPipeline: HardwareRayPipeline? = null
    private var sharcResolvePipeline: HardwareRayPipeline? = null
    private var takerPipeline: HardwareRayPipeline? = null
    private var takerProfilePipeline: HardwareRayPipeline? = null
    private var takerProfiler: TakerProfiler? = null
    private var exposureMeter: ExposureMeter? = null
    private var radianceReadback: RadianceReadback? = null
    private var takerOutput: HardwareRayOutput? = null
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
    private val neeAtReprojection = NeeAtReprojection()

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
                neeAtPreparePipeline = createPipeline(registered, "assets/lumina/shaders/nee_at_prepare.spv").also { pipeline ->
                    repeat(9) { pipeline.specialization = it }
                }
                environmentPipeline = createPipeline(registered, "assets/lumina/shaders/nee_at_environment.spv")
                skyPipeline = createPipeline(registered, "assets/lumina/shaders/sky_cache_build.spv")
                sharcResolvePipeline = createPipeline(registered, "assets/lumina/shaders/sharc_resolve.spv")
                val takerSpecs = intArrayOf(0, 1, 2, 3, GUIDE_PASS or 1, GUIDE_PASS or 3, NEE_PASS or 1, NEE_PASS or 5,
                    GLASS_PASS or 1, GLASS_PASS or 5)
                takerPipeline = createPipeline(registered, "assets/lumina/shaders/taker_gi_hw.spv").also { pipeline ->
                    for (spec in takerSpecs) pipeline.specialization = spec
                }
                // Match the opt-in device feature request in LuminaVkBootstrap.
                takerProfilePipeline = if (java.lang.Boolean.getBoolean("lumina.profile.taker")) {
                    runCatching {
                        createProfilePipeline(registered, "assets/lumina/shaders/taker_gi_profile.spv").also { pipeline ->
                            for (spec in takerSpecs) pipeline.specialization = spec
                        }
                    }.onFailure {
                        logger.warn("Taker profile pipeline unavailable (shader clock may not be supported)", it)
                    }.getOrNull()
                } else null
                takerProfiler = TakerProfiler(registered)
                exposureMeter = ExposureMeter(registered)
                radianceReadback = RadianceReadback(registered)
                LuminaExposure.reset()
                takerOutput = HardwareRayOutput(registered)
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

    fun resetReference() { state?.reference?.invalidate() }
    fun referenceSamples(): Int = state?.reference?.progress?.samples ?: 0

    fun pollExposure() { exposureMeter?.poll() }

    /** Latest resolved radiance and guide validity (reference tool), see [RadianceReadback.poll]. */
    internal fun pollRadiance(): Pair<RadianceReadback.Frame, Pair<Int, Int>>? {
        val readback = radianceReadback ?: return null
        return readback.poll()?.let { it to readback.size() }
    }

    internal fun discardRadiance() { radianceReadback?.discardCompleted() }

    fun invalidate() {
        dimensionEpoch.incrementAndGet()
        neeAtReprojection.invalidate()
        state?.invalidate()
    }

    internal fun releaseWorldResources() {
        dimensionEpoch.incrementAndGet()
        neeAtReprojection.invalidate()
        lastDirectGuides = null
        radianceReadback?.close()
        radianceReadback = null
        takerOutput?.close()
        guideOutputs.values.forEach { it.close() }
        state?.close()
        state = null
    }

    fun markBlockChanged(pos: net.minecraft.core.BlockPos) {
        state?.sharc?.markBlockChanged(pos)
    }

    /** One command buffer: taker, copy. */
    fun render(frame: GiverTakerFrame): Boolean {
        if (System.getenv("LUMINA_DISABLE_HW_GI_DISPATCH") == "1") return false
        if (!HardwareRaySupport.available() || frame.width <= 0 || frame.height <= 0) return false
        val activeContext = context ?: return false
        val activeState = state ?: return false
        val taker = takerPipeline ?: return false
        val neeAtPrepare = neeAtPreparePipeline ?: return false
        val environment = environmentPipeline ?: return false
        val sky = skyPipeline ?: return false
        val output = takerOutput ?: return false
        val descriptorSlot = descriptorRing.acquire(activeContext.completedToken()) ?: return false
        val accelerationBindings = HardwareRayAcceleration.bindingsFor(activeContext) ?: return false
        return try {
            if (frame.anchorVersion != accelerationBindings.anchorVersion) return false
            runCatching {
                val lights = activeState.lightsForFrame(LuminaConfig.neeAt && frame.neeAtScene != null)
                val sharcResolve = sharcResolvePipeline?.takeIf {
                    lights != null && LuminaConfig.sharc && !LuminaConfig.referenceMode
                }
                val commandBuffer = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_COMMAND).use {
                    activeContext.allocateRecordingCommandBuffer()
                }
                val storageOutput = output.ensure(frame.width, frame.height)
                output.transitionLayoutIfNeeded(commandBuffer)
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
                            samplesPerPixel = frame.takerSamplesPerPixel,
                            maxDistance = frame.accelMaxDistance,
                            rrGuides = frame.specularReprojection != null,
                            diffuseBounces = LuminaConfig.diffuseMaxBounces,
                            neeAt = LuminaConfig.neeAt,
                            neeCandidates = LuminaConfig.neeAtCandidates,
                            referenceMode = LuminaConfig.referenceMode,
                            fixedSeed = profileSeed,
                        )
                    )
                }

                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_DISPATCH_RECORD).use {
                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GI).use {
                    val reference = activeState.reference
                    extraStorageMap[HardwareGiverTakerGiLayout.ACCUMULATION_BINDING] = if (LuminaConfig.referenceMode) {
                        StorageBufferBinding(reference.prepare(frame))
                    } else {
                        reference.release()
                        StorageBufferBinding(activeState.unusedStorage.handle())
                    }
                    val settings = buildSettings(frame, sharc = sharcResolve != null)
                    extraStorageMap[HardwareGiverTakerGiLayout.SKY_CACHE_BINDING] = StorageBufferBinding(activeState.skyCache.handle())

                    val albedoBinding = requireBinding(frame.albedo)
                    val normalBinding = requireBinding(frame.normal)
                    prepareFrameBindings(frame, activeState, commandBuffer, descriptorSlot, lights, sharcResolve != null)
                    taker.writeSettings(settings, descriptorSlot)
                    neeAtPrepare.useSettingsOf(taker)
                    environment.useSettingsOf(taker)
                    sky.useSettingsOf(taker)
                    updateBindings(environment, albedoBinding, normalBinding, storageOutput, accelerationBindings, storageGuides)
                    updateBindings(sky, albedoBinding, normalBinding, storageOutput, accelerationBindings, storageGuides)
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_SKY_CACHE).use {
                        // The previous frame's sky readers precede this rewrite in queue order.
                        recordComputeBarrier(commandBuffer)
                        sky.dispatchGroups(commandBuffer, (GpuSkyCache.WIDTH + GpuSkyCache.GROUP_X - 1) / GpuSkyCache.GROUP_X,
                            (GpuSkyCache.HEIGHT + GpuSkyCache.GROUP_Y - 1) / GpuSkyCache.GROUP_Y)
                        recordComputeBarrier(commandBuffer)
                    }
                    if (sharcResolve != null) {
                        LuminaFrameProfiler.gpu(commandBuffer, "g-sharc-resolve").use {
                            sharcResolve.useSettingsOf(taker)
                            updateBindings(sharcResolve, albedoBinding, normalBinding, storageOutput, accelerationBindings, storageGuides)
                            sharcResolve.dispatchGroups(commandBuffer, SharcCache.CAPACITY / 64, 1)
                            recordComputeBarrier(commandBuffer)
                        }
                    }
                    updateBindings(neeAtPrepare, albedoBinding, normalBinding, storageOutput, accelerationBindings, storageGuides)
                    if (lights != null && !(LuminaConfig.referenceMode &&
                        reference.progress.samplesThisFrame(LuminaConfig.referenceSamples) == 0)) {
                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_NEE_AT).use {
                            val groups = (lights.lightCount + 64) / 64
                            LuminaFrameProfiler.gpu(commandBuffer, "g-nee-environment").use {
                                // Phase 0 neither reads nor writes the environment records; its barrier orders them for phase 2.
                                environment.dispatchGroups(commandBuffer, 1, 1)
                            }
                            LuminaFrameProfiler.gpu(commandBuffer, "g-nee-histogram").use {
                                neeAtPrepare.specialization = 0
                                neeAtPrepare.dispatchGroups(commandBuffer, groups, 1, phase = 0)
                                recordComputeBarrier(commandBuffer)
                                neeAtPrepare.specialization = 1
                                neeAtPrepare.dispatch(commandBuffer, frame.width, frame.height, phase = 1)
                                recordComputeBarrier(commandBuffer)
                            }
                            LuminaFrameProfiler.gpu(commandBuffer, "g-nee-proxies").use {
                                neeAtPrepare.specialization = 2
                                neeAtPrepare.dispatchGroups(commandBuffer, groups, 1, phase = 2)
                                recordComputeBarrier(commandBuffer)
                                neeAtPrepare.specialization = 3
                                neeAtPrepare.dispatchGroups(commandBuffer, 1, 1, phase = 3)
                                recordComputeBarrier(commandBuffer)
                                neeAtPrepare.specialization = 4
                                neeAtPrepare.dispatchGroups(commandBuffer, groups, 1, phase = 4)
                                recordComputeBarrier(commandBuffer)
                            }
                            LuminaFrameProfiler.gpu(commandBuffer, "g-nee-feedback").use {
                                // Reproject once, blend the half-resolution layer, then merge it back.
                                neeAtPrepare.specialization = 5
                                neeAtPrepare.dispatch(commandBuffer, frame.width, frame.height, phase = 5)
                                recordComputeBarrier(commandBuffer)
                                neeAtPrepare.specialization = 6
                                neeAtPrepare.dispatch(commandBuffer, (frame.width + 1) / 2, (frame.height + 1) / 2, phase = 6)
                                recordComputeBarrier(commandBuffer)
                                neeAtPrepare.specialization = 8
                                neeAtPrepare.dispatch(commandBuffer, frame.width, frame.height, phase = 8)
                                recordComputeBarrier(commandBuffer)
                            }
                            LuminaFrameProfiler.gpu(commandBuffer, "g-nee-tiles").use {
                                neeAtPrepare.specialization = 7
                                neeAtPrepare.dispatchGroups(commandBuffer, lights.tilesX(frame.width), lights.tilesY(frame.height), phase = 7)
                                recordComputeBarrier(commandBuffer)
                            }
                        }
                    }

                    val profiler = takerProfiler
                    val profilePipeline = takerProfilePipeline
                    val profileBuffer = if (profilePipeline != null) {
                        profiler?.prepare(commandBuffer, frame.width, frame.height, frame.frameIndex)
                    } else null

                    val activeTaker = if (profileBuffer != null && profilePipeline != null) profilePipeline else taker
                    val rrGuides = frame.specularReprojection != null
                    val pathSpec = (if (LuminaConfig.neeAt) 1 else 0) or
                        (if (rrGuides) 2 else 0) or (if (LuminaConfig.referenceMode) 4 else 0) or
                        (if (!LuminaConfig.referenceMode && LuminaConfig.takerSamplesPerPixel > 1) 8 else 0)
                    // Matches the shader's sample count (settings sunDirection.w); each sample is its own dispatch.
                    val samples = if (pathSpec and 8 != 0) frame.takerSamplesPerPixel.coerceIn(1, 16) else 1
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_TAKER).use {
                        activeTaker.useSettingsOf(taker)
                        updateBindings(activeTaker, albedoBinding, normalBinding, storageOutput, accelerationBindings, storageGuides, profileBuffer)
                        for (sample in 0 until samples) {
                            if (sample > 0) recordComputeBarrier(commandBuffer)
                            activeTaker.specialization = pathSpec
                            activeTaker.dispatch(commandBuffer, frame.width, frame.height, phase = sample)
                            // RR guides, and the camera fog when the NEE pass finishes the pixel.
                            if (sample == 0 && (rrGuides || (LuminaConfig.neeAt && LuminaConfig.tyndallEffect))) {
                                recordComputeBarrier(commandBuffer)
                                activeTaker.specialization = pathSpec or GUIDE_PASS
                                activeTaker.dispatch(commandBuffer, frame.width, frame.height)
                            }
                            // NEE-AT runs as its own pass over the requests the path pass stored.
                            if (LuminaConfig.neeAt) {
                                recordComputeBarrier(commandBuffer)
                                activeTaker.specialization = NEE_PASS or (pathSpec and (1 or 4 or 8))
                                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_TAKER_NEE).use {
                                    activeTaker.dispatch(commandBuffer, frame.width, frame.height, phase = sample)
                                    // Shadow rays the NEE pass found meeting glass or water; queue entries
                                    // fill workgroups in order and the excess groups exit at once.
                                    recordComputeBarrier(commandBuffer)
                                    activeTaker.specialization = GLASS_PASS or (pathSpec and (1 or 4 or 8))
                                    activeTaker.dispatch(commandBuffer, frame.width, frame.height, phase = sample)
                                }
                            }
                        }
                    }
                    if (profileBuffer != null) {
                        profiler?.finish(commandBuffer)
                    }

                    recordComputeBarrier(commandBuffer)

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
                                requireBinding(frame.sceneDepth),
                                storageGuides.getValue(HardwareGiverTakerGiLayout.DIFFUSE_OUTPUT_BINDING), descriptorSlot)
                        }
                        lastDirectGuides = me.snowmii.dlss.api.RayReconstructionGuides(
                            noisyColor = storageOutput.toDlss(),
                            diffuseAlbedo = storageGuides.getValue(HardwareGiverTakerGiLayout.DIFFUSE_OUTPUT_BINDING).toDlss(),
                            specularAlbedo = storageGuides.getValue(HardwareGiverTakerGiLayout.SPECULAR_OUTPUT_BINDING).toDlss(),
                            normalRoughness = storageGuides.getValue(HardwareGiverTakerGiLayout.NORMAL_OUTPUT_BINDING).toDlss(),
                            resetHistory = false,
                            depth = storageGuides.getValue(HardwareGiverTakerGiLayout.DEPTH_OUTPUT_BINDING).toDlss(),
                            specularMotion = storageGuides.getValue(HardwareGiverTakerGiLayout.SPECULAR_MOTION_OUTPUT_BINDING).toDlss(),
                            biasCurrentColor = biasCurrentColor?.toDlss(),
                        )
                    } else {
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
                me.snowmii.lumina.ReferenceScenario.rendered(frame.width, frame.height)
                descriptorRing.markUsed(descriptorSlot, token)
                accelerationBindings.markSubmitted(token)
                lights?.submitted(token)
                if (LuminaConfig.referenceMode) activeState.reference.progress.submitted(LuminaConfig.referenceSamples)
                neeAtReprojection.submitted(frame)
                takerProfiler?.submitted(token)
                exposureMeter?.submitted(token)
                radianceReadback?.submitted(token)
                true
            }.onFailure { error ->
                neeAtReprojection.invalidate()
                activeState.invalidate()
                logger.warn("Primary-surface path tracing failed", error)
            }.getOrDefault(false)
        } finally {
            accelerationBindings.close()
        }
    }

    private fun prepareFrameBindings(
        frame: GiverTakerFrame, activeState: HardwareGiverTakerGiState, commandBuffer: VkCommandBuffer, slot: Int,
        lights: NeeAtLights?, sharc: Boolean,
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
        val lightScene = frame.neeAtScene
        extraStorageMap[HardwareGiverTakerGiLayout.NEE_AT_STORAGE_BINDING] = StorageBufferBinding(
            if (lights != null && lightScene != null) lights.prepare(commandBuffer, slot, frame, lightScene)
            else activeState.unusedStorage.handle()
        )
        extraStorageMap[HardwareGiverTakerGiLayout.NEE_AT_COMPACT_SAMPLES_BINDING] =
            extraStorageMap.getValue(HardwareGiverTakerGiLayout.NEE_AT_STORAGE_BINDING)
        extraStorageMap[HardwareGiverTakerGiLayout.SHARC_STORAGE_BINDING] = StorageBufferBinding(
            if (sharc) {
                val fog = LuminaConfig.tyndallEffect
                activeState.sharc.prepare(commandBuffer, if (fog) LuminaConfig.tyndallDensity else 0.0,
                    if (fog) LuminaConfig.waterTyndallDensity else 0.0)
                activeState.sharc.handle()
            } else {
                activeState.sharc.invalidate()
                activeState.unusedStorage.handle()
            }
        )
    }

    private fun updateBindings(
        pipeline: HardwareRayPipeline,
        albedo: ImageBinding,
        normal: ImageBinding,
        storageOutput: ImageBinding,
        accelerationBindings: HardwareRayAcceleration.Bindings,
        storageGuides: Map<Int, ImageBinding>,
        profileBufferHandle: Long? = null,
    ) {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_BINDINGS).use {
            if (profileBufferHandle != null) {
                extraStorageMap[HardwareGiverTakerGiLayout.TAKER_PROFILE_BINDING] = StorageBufferBinding(profileBufferHandle)
            } else {
                extraStorageMap[HardwareGiverTakerGiLayout.TAKER_PROFILE_BINDING] =
                    StorageBufferBinding(requireNotNull(state).unusedStorage.handle())
            }

            pipeline.updateFrameBindings(
                albedo, normal, storageOutput,
                tlas = accelerationBindings.tlasHandle,
                geometryTable = accelerationBindings.geometryTableHandle,
                geometryTableOffset = accelerationBindings.geometryTableOffset,
                geometryTableSize = accelerationBindings.geometryTableSize,
                extraTextures = extraTexturesList,
                extraStorageBuffers = extraStorageMap,
                extraStorageImages = storageGuides,
            )
        }
    }

    private fun buildSettings(frame: GiverTakerFrame, sharc: Boolean): ByteBuffer {
        // Raster positions and mc-dlss reprojection are camera-relative. Both surface and eye
        // receive the same anchor offset; subtracting the eye before clip projection cancels
        // that offset, so an anchor transition does not invalidate or translate clip history.
        val buffer = settingsScratch?.clear()
            ?: MemoryUtil.memAlloc(HardwareRayPipeline.SETTINGS_SIZE).also { settingsScratch = it }
        val reference = if (LuminaConfig.referenceMode) checkNotNull(state).reference.progress else null
        MemoryStack.stackPush().use { stack ->
            val settings = Std140Builder.onStack(stack, HardwareRayPipeline.SETTINGS_SIZE)
                .putVec4(
                    frame.accelMaxDistance.coerceAtLeast(0.001f),
                    frame.takerMaxBounces.coerceIn(0, 16).toFloat(),
                    LuminaConfig.diffuseMaxBounces.toFloat(),
                    frame.transparentIor,
                )
                .putMat4f(frame.viewToWorld)
                .putMat4f(frame.projection)
                .putIVec4(frame.currentSectionX, frame.currentSectionY, frame.currentSectionZ, frame.width)
                .putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
                .putIVec4(
                    if (frame.specularReprojection != null) 1 else 0,
                    if (reference != null && reference.priorSamples >= 0) reference.samples else profileSeed ?: frame.frameIndex,
                    (if (frame.russianRoulette) 8 else 0) or
                        (if (frame.cameraInWater) 16 else 0) or
                        (if (LuminaConfig.tyndallEffect) 32 else 0) or
                        (if (sharc) 64 else 0) or
                        (LuminaConfig.tyndallDensity.toFloat().toRawBits() and LuminaConfig.TYNDALL_DENSITY_MASK),
                    reference?.priorSamples ?: -1,
                )
                .putVec4(frame.skyColor.x, frame.skyColor.y, frame.skyColor.z, LuminaConfig.waterTyndallDensity.toFloat())
                .putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, 0f)
                .putVec4(
                    frame.skylight.sunDirection.x,
                    frame.skylight.sunDirection.y,
                    frame.skylight.sunDirection.z,
                    reference?.samplesThisFrame(LuminaConfig.referenceSamples)?.toFloat() ?: frame.takerSamplesPerPixel.toFloat(),
                )
                .putVec4(
                    frame.skylight.sunIntensity,
                    frame.skylight.moonIntensity,
                    frame.skylight.diskAngularRadiusRadians,
                    0f,
                )
                .putMat4f(neeAtReprojection.matrix(frame))
                .putIVec4(
                    if (LuminaConfig.neeAt) 1 else 0,
                    LuminaConfig.neeAtCandidates,
                    LuminaConfig.neeAtLocalShare or (LuminaConfig.neeAtGlobalFeedback shl 8) or
                        (LuminaConfig.russianRouletteStart shl 16) or (LuminaConfig.neeAtMaxVertex shl 24),
                    LuminaConfig.neeAtHistoryDropoff.toFloat().toRawBits(),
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
                VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or
                    VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT or
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT or VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT or
                    VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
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
        descriptorCount = HardwareGiverTakerGiLayout.DESCRIPTOR_COUNT,
        tlasBinding = 5,
        geometryTableBinding = 7,
        extraStorageBufferBindings = HardwareGiverTakerGiLayout.STORAGE_BINDINGS,
    )

    private fun closeResources() {
        context?.waitForDeviceIdle()
        neeAtReprojection.invalidate()
        neeAtPreparePipeline?.close()
        neeAtPreparePipeline = null
        environmentPipeline?.close()
        environmentPipeline = null
        skyPipeline?.close()
        skyPipeline = null
        sharcResolvePipeline?.close()
        sharcResolvePipeline = null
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

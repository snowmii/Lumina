package me.snowmii.lumina.engine.gi

import me.snowmii.dlss.api.RayReconstructionGuides
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.setting.DebugView
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.ReflectionGuideMode
import me.snowmii.lumina.setting.ReliefMode
import me.snowmii.lumina.setting.SubsurfaceMode
import me.snowmii.lumina.debug.GpuCaptureSettings
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.engine.HardwareComputePipeline
import me.snowmii.lumina.engine.HardwareRayTracingPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.frame.copyTracedDepth
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.exposure.ExposureMeter
import me.snowmii.lumina.engine.exposure.TonemapPass
import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.engine.material.labpbr.MAX_RELIEF_DEPTH
import me.snowmii.lumina.engine.requireBinding
import me.snowmii.lumina.frame.toDlss
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.client.resources.model.sprite.AtlasManager
import org.joml.Matrix4f
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

internal const val NEE_AT_MODE = 1
internal const val RR_GUIDES_MODE = 2
internal const val REFLECTION_ALWAYS_MODE = 4
internal const val NO_BOUNCES_MODE = 512
internal const val BOUNCE_NEE_MODE = 1024
internal const val MULTI_SAMPLE_MODE = 4096
internal const val RELIEF_MODE = 1 shl 14
internal const val REFLECTION_PASS_MODE = 1 shl 15

object HardwarePathTracer : AutoCloseable {
    private val dispatchDisabled = System.getenv("LUMINA_DISABLE_HW_GI_DISPATCH") == "1"

    private val logger = LoggerFactory.getLogger("lumina-path-tracer")
    private val profileSeed: Int? = if (System.getProperty("lumina.profile.directory") != null)
        Integer.getInteger("lumina.profile.seed") else null
    @Volatile private var context: VulkanContext? = null
    @Volatile private var state: PathTraceState? = null
    @Volatile private var textureArray: TracerTextureArray? = null
    private var pathPipelines: PathPipelines? = null
    private var backgroundCompile: CompletableFuture<Void>? = null
    private var lastShaderDir: Path? = null
    private val shaderOverrides = HashSet<String>()
    private var exposureMeter: ExposureMeter? = null
    private var tonemapPass: TonemapPass? = null
    private var radianceReadback: RadianceReadback? = null
    private var pathOutput: HardwareRayOutput? = null
    private var guideOutputs: Map<Int, HardwareRayOutput> = emptyMap()
    var lastDirectGuides: RayReconstructionGuides? = null
        private set
    private var renderedDepth: ImageBinding? = null
    private var overlayDepthImage: ImageBinding? = null
    private val dimensionEpoch = AtomicInteger()
    private var settingsScratch: ByteBuffer? = null
    private val skySettingsScratch = FloatArray(6)
    private var materialTextures = emptyList<ImageBinding>()
    private val extraStorageMap = HashMap<Int, StorageBufferBinding>(8)
    private val storageGuidesMap = HashMap<Int, ImageBinding>(8)
    private val neeAtReprojection = NeeAtReprojection()
    private val inverseProjection = Matrix4f()
    private val identityMatrix = Matrix4f()

    init {
        VulkanContext.onRegistered { registered ->
            runCatching {
                closeResources()
                dimensionEpoch.incrementAndGet()
                if (!registered.rayTracingPipelineEnabled) {
                    logger.warn("Hardware GI disabled: VK_KHR_ray_tracing_pipeline is unavailable")
                    return@onRegistered
                }
                context = registered
                textureArray = TracerTextureArray(registered,
                    PathTraceLayout.DESCRIPTOR_COUNT - PathTraceLayout.OMITTED_BINDINGS.size)
                pathPipelines = PathPipelines(registered)
                precompileForConfig()
                exposureMeter = ExposureMeter(registered)
                tonemapPass = TonemapPass(registered)
                LuminaExposure.reset()
                pathOutput = HardwareRayOutput(registered)
                guideOutputs = mapOf(
                    PathTraceLayout.NORMAL_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
                    PathTraceLayout.DIFFUSE_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
                    PathTraceLayout.SPECULAR_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
                    PathTraceLayout.DEPTH_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R32_SFLOAT),
                    PathTraceLayout.SPECULAR_MOTION_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16_SFLOAT),
                    PathTraceLayout.SPECULAR_HIT_DISTANCE_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
                    PathTraceLayout.BIAS_CURRENT_COLOR_OUTPUT_BINDING to HardwareRayOutput(registered, VK10.VK_FORMAT_R8_UNORM),
                )
            }.onFailure {
                runCatching { closeResources() }
                logger.warn("Path tracer storage init failed", it)
            }
        }
    }

    fun install() = Unit

    /**
     * Builds, on background threads, the path-wave pipelines for every spec the current settings can reach,
     * so neither joining a world nor the first NEE-AT light catalog stalls a frame on pipeline creation.
     * Render thread only.
     */
    fun precompileForConfig() {
        val wave = pathPipelines?.wave ?: return
        val reference = LuminaConfig.referenceMode
        val bounces = LuminaConfig.maxBounces
        val multiSample = LuminaConfig.samplesPerPixel > 1 || reference
        val lightChoices = if (LuminaConfig.neeAt) listOf(false, true) else listOf(false)
        val specs = lightChoices.flatMap { lights ->
            listOf(false, true).map { rrGuides -> pathSpec(lights, rrGuides, bounces, multiSample) }
        }
        val previous = backgroundCompile ?: CompletableFuture.completedFuture(null)
        backgroundCompile = previous.thenRunAsync {
            runCatching { wave.precompile(specs) }
                .onFailure { logger.warn("Background pipeline precompile failed", it) }
        }
    }

    private fun awaitBackgroundCompile() {
        backgroundCompile?.join()
        backgroundCompile = null
    }

    private fun pathSpec(lights: Boolean, rrGuides: Boolean, bounces: Int, multiSample: Boolean): Int =
        (if (lights) NEE_AT_MODE else 0) or
            (if (rrGuides) RR_GUIDES_MODE else 0) or
            (if (bounces <= 0) NO_BOUNCES_MODE else 0) or
            (if (lights && bounces > 0 && LuminaConfig.neeMaxBounce > 0) BOUNCE_NEE_MODE else 0) or
            (if (multiSample) MULTI_SAMPLE_MODE else 0) or
            (if (LuminaConfig.reflectionGuides == ReflectionGuideMode.ALWAYS) REFLECTION_ALWAYS_MODE else 0) or
            (if (LuminaConfig.reliefMode != ReliefMode.OFF) RELIEF_MODE else 0)

    @JvmStatic
    fun clearTexturesAfterAtlasDrain() {
        textureArray?.clearAfterCompletion()
        materialTextures = emptyList()
    }

    internal fun prepareTextureArray(blockAtlas: GpuTextureView, atlases: AtlasManager): TracerTextureArray? =
        textureArray?.also { it.setBlockAtlas(blockAtlas, atlases) }

    internal fun textureCapacity(): Int = textureArray?.capacity ?: 0
    internal fun textureUsed(): Int = textureArray?.usedCount ?: 0

    @JvmStatic
    fun textureViewClosed() {
        textureArray?.noteViewClosed()
    }

    fun resetReference() { state?.reference?.invalidate() }
    fun referenceSamples(): Int = state?.reference?.progress?.samples ?: 0

    internal fun bounceStepTotals(): BounceStepTiming.Totals? = state?.bounceSteps?.totals

    fun pollExposure() { exposureMeter?.poll() }

    internal fun pollRadiance(): Pair<RadianceReadback.Frame, Pair<Int, Int>>? {
        val readback = radianceReadback ?: return null
        return readback.poll()?.let { it to readback.size() }
    }

    internal fun discardRadiance() { radianceReadback?.discardCompleted() }

    internal fun sectionsChanged(@Suppress("UNUSED_PARAMETER") sectionKeys: List<Long>) = Unit

    internal fun discardGuides() {
        lastDirectGuides = null
    }

    fun invalidate() {
        discardGuides()
        dimensionEpoch.incrementAndGet()
        neeAtReprojection.invalidate()
        state?.invalidate()
    }

    internal fun releaseWorldResources() {
        dimensionEpoch.incrementAndGet()
        neeAtReprojection.invalidate()
        lastDirectGuides = null
        renderedDepth = null
        overlayDepthImage = null
        radianceReadback?.close()
        radianceReadback = null
        pathOutput?.close()
        guideOutputs.values.forEach { it.close() }
        state?.close()
        state = null
    }

    /**
     * Swaps the path-tracing shaders to the `.spv` files in [directory], or back to the classpath copies when null.
     * Render thread only, between frames: pipelines are rebuilt, and the replaced ones retire after the last submitted work.
     */
    fun reloadShaders(directory: Path?) {
        if (directory == lastShaderDir || context == null) return
        awaitBackgroundCompile()
        val active = pathPipelines ?: return
        val swapped = active.standalone.mapNotNull { swapShader(it, directory) } +
            active.wave.reloadShaders({ swapShader(it, directory) }, { swapRtShader(it, directory) })
        lastShaderDir = directory
        logger.info("Shaders reloaded from {}: {}", directory ?: "classpath", swapped)
    }

    private fun swapRtShader(rt: HardwareRayTracingPipeline, directory: Path?): String? {
        val name = HardwareRayTracingPipeline.RESOURCE.substringAfterLast('/')
        val override = directory?.resolve(name)?.takeIf { Files.isRegularFile(it) }
        if (override == null && name !in shaderOverrides) return null
        val bytes = if (override == null) {
            checkNotNull(javaClass.classLoader.getResourceAsStream(HardwareRayTracingPipeline.RESOURCE)).use { it.readAllBytes() }
        } else Files.readAllBytes(override)
        rt.reloadSpirv(bytes)
        if (override == null) shaderOverrides.remove(name) else shaderOverrides.add(name)
        return name
    }

    private fun swapShader(pipeline: HardwareComputePipeline, directory: Path?): String? {
        val name = pipeline.shaderResource.substringAfterLast('/')
        val override = directory?.resolve(name)?.takeIf { Files.isRegularFile(it) }
        if (override == null && name !in shaderOverrides) return null
        val bytes = if (override == null) {
            checkNotNull(javaClass.classLoader.getResourceAsStream(pipeline.shaderResource)).use { it.readAllBytes() }
        } else Files.readAllBytes(override)
        pipeline.reloadSpirv(bytes)
        if (override == null) shaderOverrides.remove(name) else shaderOverrides.add(name)
        return name
    }

    @JvmStatic
    fun copyOverlayDepth(targetDepth: GpuTextureView, jitterUvX: Float = 0f, jitterUvY: Float = 0f): Boolean {
        val activeContext = context ?: return false
        val source = overlayDepthImage ?: return false
        return copyTracedDepth(activeContext, source, targetDepth, jitterUvX, jitterUvY)
    }

    fun render(
        frame: PathTraceFrame,
        overlayDepth: Boolean = false,
        captureRadiance: Boolean = false,
        onRendered: ((Int, Int) -> Unit)? = null,
    ): Boolean {
        overlayDepthImage = null
        lastDirectGuides = null
        if (dispatchDisabled) return false
        if (frame.width <= 0 || frame.height <= 0) return false
        val activeContext = context ?: return false
        if (!PathTraceState.fitsPrimaryHits(frame.width, frame.height, activeContext.maxStorageBufferRange)) return false
        val active = pathPipelines ?: return false
        val wave = active.wave
        if (frame.width.toLong() * frame.height > wave.maxDispatchPixels) return false
        val bindingOwner = wave.bindingOwner
        val output = pathOutput ?: return false
        val referenceTarget = LuminaConfig.referenceSamples.takeIf { LuminaConfig.referenceMode }
        val accelerationBindings = TerrainAccel.bindingsFor(activeContext) ?: return false
        return try {
            if (frame.anchorVersion != accelerationBindings.anchorVersion) return false
            runCatching {
                val activeState = state ?: PathTraceState(activeContext).also { state = it }
                val accumulation = if (referenceTarget != null) {
                    activeState.reference.prepare(frame)
                } else {
                    activeState.reference.release()
                    activeState.unusedStorage.handle()
                }
                val referenceComplete = referenceTarget != null && activeState.reference.progress.samplesThisFrame(referenceTarget) == 0
                val debugView = LuminaConfig.debugView != DebugView.OFF
                val lights = if (referenceComplete || debugView) null else activeState.lightsForFrame(LuminaConfig.neeAt && frame.neeAtScene != null)
                if (radianceReadback == null) radianceReadback = RadianceReadback(activeContext)
                val commandBuffer = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_COMMAND).use {
                    activeContext.allocateRecordingCommandBuffer()
                }
                val rrGuides = frame.specularReprojection != null
                val skySettings = skySettingsScratch
                skySettings[0] = frame.skylight.sunDirection.x
                skySettings[1] = frame.skylight.sunDirection.y
                skySettings[2] = frame.skylight.sunDirection.z
                skySettings[3] = frame.skylight.sunIntensity
                skySettings[4] = frame.skylight.moonIntensity
                skySettings[5] = frame.skylight.diskAngularRadiusRadians
                val skyChanged = !skySettings.contentEquals(activeState.skySettings)
                val storageOutput = output.ensure(frame.width, frame.height)
                output.transitionLayoutIfNeeded(commandBuffer)
                val depthNeeded = overlayDepth || lights != null
                val storageGuides = prepareGuides(commandBuffer, frame, rrGuides, depthNeeded)
                val depthImage = storageGuides.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING)
                val refreshReferenceDepth = overlayDepth && referenceComplete && renderedDepth != depthImage
                LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_INPUT).use {
                    recordRenderInputBarrier(commandBuffer)
                }
                val tlas = accelerationBindings.tlasHandle
                if (tlas == 0L) {
                    val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
                    accelerationBindings.markSubmitted(token)
                    return@runCatching false
                }

                if (LuminaFrameProfiler.isCapturing()) recordCaptureSettings(frame, rrGuides, lights != null, referenceTarget != null)

                var guides: RayReconstructionGuides? = null
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_DISPATCH_RECORD).use {
                    LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GI).use {
                        extraStorageMap[PathTraceLayout.ACCUMULATION_BINDING] = StorageBufferBinding(accumulation)
                        extraStorageMap[PathTraceLayout.PROXY_REQUEST_BINDING] = StorageBufferBinding(
                            accelerationBindings.proxyRequestBufferHandle, 0L, accelerationBindings.proxyRequestSizeBytes,
                        )
                        extraStorageMap[PathTraceLayout.SKY_CACHE_BINDING] = StorageBufferBinding(activeState.skyCache.handle())
                        val worldGrid = activeState.worldGrid
                        extraStorageMap[PathTraceLayout.WORLD_GRID_BINDING] = StorageBufferBinding(worldGrid.handle())
                        val primaryHitsBuffer = activeState.primaryHits(frame.width, frame.height)
                        extraStorageMap[PathTraceLayout.PRIMARY_HIT_BINDING] = StorageBufferBinding(primaryHitsBuffer)
                        extraStorageMap[PathTraceLayout.SHARC_STORAGE_BINDING] =
                            StorageBufferBinding(activeState.bounceSteps?.handle() ?: activeState.unusedStorage.handle())
                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GI_PREP).use {
                            if (!referenceComplete) LuminaFrameProfiler.captureGpu(commandBuffer, "g-proxy-clear") {
                                accelerationBindings.clearProxyRequests(commandBuffer)
                            }
                            worldGrid.prepare(commandBuffer)
                            activeState.bounceSteps?.clearOnce(commandBuffer)
                            prepareFrameBindings(frame, activeState, commandBuffer, lights, skyChanged)
                        }
                        val settings = buildSettings(
                            frame, lights != null, depthNeeded && !rrGuides,
                            activeState.reference.progress, referenceTarget, worldGrid.frame,
                        )
                        bindingOwner.writeSettings(settings)
                        updateBindings(bindingOwner, storageOutput, accelerationBindings, storageGuides)
                        val multiSample = frame.samplesPerPixel > 1 || referenceTarget != null
                        val bounceLimit = if (debugView || frame.maxBounces <= 0) 0
                            else frame.maxBounces.coerceAtMost(LuminaConfig.intRange(LuminaConfig::maxBounces).last)
                        val pathSpec = pathSpec(lights != null, rrGuides, bounceLimit, multiSample)
                        val samples = if (multiSample) {
                            (referenceTarget?.let(activeState.reference.progress::samplesThisFrame) ?: frame.samplesPerPixel)
                                .coerceIn(LuminaConfig.intRange(LuminaConfig::samplesPerPixel))
                        } else 1
                        val waveFrame = PathWaveFrame(frame.width, frame.height, pathSpec)
                        wave.precompile(listOf(pathSpec))
                        wave.useSettingsOf(bindingOwner)

                        if (skyChanged) recordSkyCache(commandBuffer, active.sky, bindingOwner)
                        if (!referenceComplete) {
                            activeState.recordQueueReset(commandBuffer)
                            wave.traceCamera(commandBuffer, waveFrame, sample = 0)
                        } else if (refreshReferenceDepth) {
                            active.primaryDepth.useSettingsOf(bindingOwner)
                            LuminaFrameProfiler.gpu(commandBuffer, "g-primary-depth").use {
                                active.primaryDepth.dispatch(commandBuffer, frame.width, frame.height)
                                recordComputeBarrier(commandBuffer)
                            }
                        }

                        if (lights != null && !referenceComplete) {
                            recordNeeAt(commandBuffer, active, bindingOwner, lights, activeContext.maxComputeWorkGroupCountX)
                        }

                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_PATHS).use {
                            if (referenceComplete) {
                                if (debugView) wave.traceDebug(commandBuffer, waveFrame, sample = 0)
                                else wave.tracePrimary(commandBuffer, waveFrame, sample = 0, hasBounces = false)
                            } else {
                                for (sample in 0 until samples) {
                                    if (sample > 0) {
                                        activeState.recordQueueReset(commandBuffer)
                                        wave.traceCamera(commandBuffer, waveFrame, sample)
                                    }
                                    if (debugView) {
                                        wave.traceDebug(commandBuffer, waveFrame, sample)
                                    } else {
                                        wave.tracePrimary(commandBuffer, waveFrame, sample, hasBounces = bounceLimit > 0)
                                        if (bounceLimit > 0) {
                                            wave.traceBounces(commandBuffer, waveFrame, sample, activeState.bounceTraceArgsAddress())
                                            wave.traceReflections(
                                                commandBuffer, waveFrame, sample, activeState.reflectionTraceArgsAddress(),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (rrGuides && !referenceComplete) {
                            LuminaFrameProfiler.gpu(commandBuffer, "g-specular-motion").use {
                                active.specularMotion.useSettingsOf(bindingOwner)
                                active.specularMotion.dispatch(commandBuffer, frame.width, frame.height)
                            }
                        }

                        if (!referenceComplete) LuminaFrameProfiler.gpu(commandBuffer, "g-world-grid-resolve").use {
                            recordComputeBarrier(commandBuffer)
                            active.worldGridResolve.useSettingsOf(bindingOwner)
                            val bucketGroups = WorldGrid.BUCKETS / WorldGrid.RESOLVE_GROUP_SIZE
                            val cellGroups = WorldGrid.CELLS / WorldGrid.RESOLVE_GROUP_SIZE
                            active.worldGridResolve.specialization = 0
                            active.worldGridResolve.dispatchGroups(commandBuffer, bucketGroups, 1, phase = worldGrid.frame)
                            recordComputeBarrier(commandBuffer)
                            active.worldGridResolve.specialization = 1
                            active.worldGridResolve.dispatchGroups(commandBuffer, cellGroups, 1, phase = worldGrid.frame)
                            recordComputeBarrier(commandBuffer)
                            active.worldGridResolve.specialization = 2
                            active.worldGridResolve.dispatchGroups(commandBuffer, cellGroups, 1, phase = worldGrid.frame)
                            recordComputeBarrier(commandBuffer)
                        }

                        if (!referenceComplete) accelerationBindings.recordProxyReadback(commandBuffer)
                        activeState.bounceSteps?.record(commandBuffer)
                        if (captureRadiance) {
                            val guides = if (rrGuides) listOfNotNull(
                                storageGuides[PathTraceLayout.NORMAL_OUTPUT_BINDING],
                                storageGuides[PathTraceLayout.DIFFUSE_OUTPUT_BINDING],
                                storageGuides[PathTraceLayout.SPECULAR_OUTPUT_BINDING],
                            ) else emptyList()
                            radianceReadback?.record(commandBuffer, listOf(storageOutput) + guides, frame.width, frame.height)
                        }

                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_EXPOSURE).use {
                            exposureMeter?.record(commandBuffer, storageOutput)
                        }

                        guides = if (rrGuides) publishGuides(commandBuffer, storageOutput, storageGuides) else null

                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_COPY).use {
                            HardwareRayOutput.copyAll(commandBuffer, listOf(output to requireBinding(frame.output)))
                        }
                    }
                }
                val token = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_SUBMIT).use {
                    activeContext.enqueueOnEngineEncoder(commandBuffer)
                }
                lastDirectGuides = guides
                if (!referenceComplete) renderedDepth = depthImage.takeIf { rrGuides || overlayDepth }
                if (refreshReferenceDepth) renderedDepth = depthImage
                if (overlayDepth) overlayDepthImage = renderedDepth
                onRendered?.invoke(frame.width, frame.height)
                accelerationBindings.markSubmitted(token)
                lights?.submitted(token)
                val prevSky = activeState.skySettings
                if (prevSky == null) activeState.skySettings = skySettings.copyOf()
                else skySettings.copyInto(prevSky)
                if (referenceTarget != null) activeState.reference.progress.submitted(referenceTarget)
                if (!referenceComplete) neeAtReprojection.submitted(frame)
                exposureMeter?.submitted(token)
                radianceReadback?.submitted(token)
                activeState.bounceSteps?.submitted(token)
                true
            }.onFailure { error ->
                neeAtReprojection.invalidate()
                state?.invalidate()
                renderedDepth = null
                overlayDepthImage = null
                logger.warn("Primary-surface path tracing failed", error)
            }.getOrDefault(false)
        } finally {
            accelerationBindings.close()
        }
    }

    private fun prepareGuides(
        commandBuffer: VkCommandBuffer, frame: PathTraceFrame, rrGuides: Boolean, depthNeeded: Boolean,
    ): Map<Int, ImageBinding> {
        storageGuidesMap.clear()
        for ((bindingId, guide) in guideOutputs) {
            val needed = rrGuides || bindingId == PathTraceLayout.DEPTH_OUTPUT_BINDING && depthNeeded
            storageGuidesMap[bindingId] = if (needed) guide.ensure(frame.width, frame.height) else guide.bindingOrCreateDummy()
            guide.transitionLayoutIfNeeded(commandBuffer)
        }
        return storageGuidesMap
    }

    private fun recordCaptureSettings(frame: PathTraceFrame, rrGuides: Boolean, neeAt: Boolean, referenceMode: Boolean) {
        LuminaFrameProfiler.recordSettings(
            GpuCaptureSettings(
                width = frame.width,
                height = frame.height,
                bounces = frame.maxBounces,
                samplesPerPixel = frame.samplesPerPixel,
                maxDistance = frame.accelMaxDistance,
                rrGuides = rrGuides,
                diffuseBounces = LuminaConfig.diffuseMaxBounces,
                neeAt = neeAt,
                referenceMode = referenceMode,
                fixedSeed = profileSeed,
            )
        )
    }

    private fun recordSkyCache(commandBuffer: VkCommandBuffer, sky: HardwareComputePipeline, bindingOwner: HardwareComputePipeline) =
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_SKY_CACHE).use {
            sky.useSettingsOf(bindingOwner)
            sky.dispatchGroups(
                commandBuffer,
                (GpuSkyCache.WIDTH + GpuSkyCache.GROUP_X - 1) / GpuSkyCache.GROUP_X,
                (GpuSkyCache.HEIGHT + GpuSkyCache.GROUP_Y - 1) / GpuSkyCache.GROUP_Y,
            )
            recordComputeBarrier(commandBuffer)
        }

    private fun recordNeeAt(
        commandBuffer: VkCommandBuffer, active: PathPipelines, bindingOwner: HardwareComputePipeline,
        lights: NeeAtLights, maxGroupsPerRow: Long,
    ) {
        if (!lights.environmentUpdateRequired && !lights.surfaceUpdateRequired && lights.tableCount == 0) return
        active.environment.useSettingsOf(bindingOwner)
        active.neeAtPrepare.useSettingsOf(bindingOwner)
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_NEE_AT).use {
            if (lights.environmentUpdateRequired) LuminaFrameProfiler.gpu(commandBuffer, "g-nee-environment").use {
                active.environment.dispatchGroups(commandBuffer, 1, 1)
                recordComputeBarrier(commandBuffer)
            }
            prepareNeeAt(commandBuffer, active, lights, maxGroupsPerRow)
        }
    }

    private fun publishGuides(
        commandBuffer: VkCommandBuffer, noisyColor: ImageBinding, guides: Map<Int, ImageBinding>,
    ): RayReconstructionGuides {
        recordGuidePublishBarrier(commandBuffer)
        return RayReconstructionGuides(
            noisyColor = noisyColor.toDlss(),
            diffuseAlbedo = guides.getValue(PathTraceLayout.DIFFUSE_OUTPUT_BINDING).toDlss(),
            specularAlbedo = guides.getValue(PathTraceLayout.SPECULAR_OUTPUT_BINDING).toDlss(),
            normalRoughness = guides.getValue(PathTraceLayout.NORMAL_OUTPUT_BINDING).toDlss(),
            display = checkNotNull(tonemapPass),
            resetHistory = false,
            depth = guides.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING).toDlss(),
            specularMotion = guides.getValue(PathTraceLayout.SPECULAR_MOTION_OUTPUT_BINDING).toDlss(),
            biasCurrentColor = guides.getValue(PathTraceLayout.BIAS_CURRENT_COLOR_OUTPUT_BINDING).toDlss(),
        )
    }

    private fun prepareNeeAt(
        commandBuffer: VkCommandBuffer, active: PathPipelines, lights: NeeAtLights, maxGroupsPerRow: Long,
    ) {
        val prepare = active.neeAtPrepare
        fun run(phase: NeeAtPhase, groups: Int) {
            if (groups == 0) return
            val rows = Math.toIntExact((groups + maxGroupsPerRow - 1) / maxGroupsPerRow)
            val columns = (groups + rows - 1) / rows
            prepare.specialization = phase.ordinal
            prepare.dispatchGroups(commandBuffer, columns, rows, phase.ordinal)
            recordComputeBarrier(commandBuffer)
        }
        if (lights.tableCount == 0 && !(lights.surfaceUpdateRequired && lights.lightCount > 0)) return
        LuminaFrameProfiler.gpu(commandBuffer, "g-nee-bake").use {
            run(NeeAtPhase.BAKE, lights.tableCount)
            if (lights.surfaceUpdateRequired && lights.lightCount > 0) {
                val groups = neeAtGroups(lights.lightCount)
                run(NeeAtPhase.CLASS_FLUX, lights.dirtyLightCount)
                run(NeeAtPhase.POWER_SUMS, groups)
                run(NeeAtPhase.POWER_TOTAL, 1)
                run(NeeAtPhase.PROXY_SUMS, groups)
                run(NeeAtPhase.GROUP_OFFSETS, 1)
                run(NeeAtPhase.PROXY_OFFSETS, groups)
                run(NeeAtPhase.SCATTER, neeAtGroups(lights.proxyBudget))
            }
        }
    }

    private fun prepareFrameBindings(
        frame: PathTraceFrame, activeState: PathTraceState, commandBuffer: VkCommandBuffer,
        lights: NeeAtLights?, skyChanged: Boolean,
    ) {
        checkNotNull(textureArray).setBlockAtlas(frame.blockAtlas)
        materialTextures = listOf(requireBinding(frame.materialAtlas), requireBinding(frame.materialLookup))
        extraStorageMap[PathTraceLayout.NEE_AT_STORAGE_BINDING] = StorageBufferBinding(
            lights?.prepare(commandBuffer, frame, requireNotNull(frame.neeAtScene), skyChanged)
                ?: activeState.unusedStorage.handle()
        )
    }

    private fun updateBindings(
        pipeline: HardwareComputePipeline,
        storageOutput: ImageBinding,
        accelerationBindings: TerrainAccel.Bindings,
        storageGuides: Map<Int, ImageBinding>,
    ) {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_BINDINGS).use {
            pipeline.updateFrameBindings(
                storageOutput,
                tlas = accelerationBindings.tlasHandle,
                geometryTable = accelerationBindings.geometryTableHandle,
                geometryTableOffset = accelerationBindings.geometryTableOffset,
                geometryTableSize = accelerationBindings.geometryTableSize,
                extraTextures = materialTextures,
                extraStorageBuffers = extraStorageMap,
                extraStorageImages = storageGuides,
            )
        }
    }

    private fun buildSettings(
        frame: PathTraceFrame,
        neeAt: Boolean,
        overlayDepth: Boolean,
        referenceProgress: ReferenceProgress,
        referenceTarget: Int?,
        worldGridFrame: Int,
    ): ByteBuffer {
        val buffer = settingsScratch?.clear()
            ?: MemoryUtil.memAlloc(HardwareComputePipeline.SETTINGS_SIZE).also { settingsScratch = it }
        val priorSamples = if (referenceTarget != null) referenceProgress.priorSamples else -1
        val feedbackReprojection = neeAtReprojection.matrix(frame)
        val cameraDelta = neeAtReprojection.cameraDelta
        val reliefDepthByte = if (LuminaConfig.reliefMode == ReliefMode.OFF) {
            0
        } else {
            val maxDepth = MAX_RELIEF_DEPTH.toDouble()
            val depth = (PbrMaterialAtlases.reliefDepth * LuminaConfig.reliefScale).coerceIn(0.0, maxDepth)
            (depth * (255.0 / maxDepth)).roundToInt().coerceIn(0, 255)
        }
        return Std140Builder.intoBuffer(buffer)
            .putVec4(
                frame.accelMaxDistance.coerceAtLeast(0.001f),
                frame.maxBounces.coerceIn(LuminaConfig.intRange(LuminaConfig::maxBounces)).toFloat(),
                LuminaConfig.diffuseMaxBounces.toFloat(),
                frame.transparentIor,
            )
            .putMat4f(frame.viewToWorld)
            .putMat4f(frame.projection)
            .putIVec4(frame.currentSectionX, frame.currentSectionY, frame.currentSectionZ, frame.width)
            .putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
            .putIVec4(
                (if (frame.specularReprojection != null) 1 else 0) or
                    (if (LuminaConfig.subsurface == SubsurfaceMode.FULL) 2 else 0) or
                    (if (LuminaConfig.subsurface != SubsurfaceMode.OFF) 4 else 0) or
                    (if (frame.upscaling) 8 else 0) or
                    (reliefDepthByte shl 8) or
                    ((frame.rainWetness.coerceIn(0f, 1f) * 255f).roundToInt() shl 16),
                when {
                    priorSamples >= 0 -> priorSamples
                    referenceTarget != null -> frame.frameIndex
                    else -> profileSeed ?: frame.frameIndex
                },
                (if (frame.russianRoulette) 8 else 0) or
                    (if (frame.cameraInWater) 16 else 0) or
                    (if (overlayDepth) 32 else 0) or
                    (LuminaConfig.debugView.ordinal shl 8),
                priorSamples,
            )
            .putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, frame.mipBias)
            .putVec4(
                frame.skylight.sunDirection.x,
                frame.skylight.sunDirection.y,
                frame.skylight.sunDirection.z,
                (referenceTarget?.let(referenceProgress::samplesThisFrame)
                    ?: frame.samplesPerPixel.coerceIn(LuminaConfig.intRange(LuminaConfig::samplesPerPixel))).toFloat(),
            )
            .putVec4(
                frame.skylight.sunIntensity,
                frame.skylight.moonIntensity,
                frame.skylight.diskAngularRadiusRadians,
                LuminaConfig.subsurfaceMeanFreePath.toFloat(),
            )
            .putMat4f(frame.specularReprojection ?: identityMatrix)
            .putIVec4(
                if (neeAt) 1 else 0,
                LuminaConfig.neeCellShare.toFloat().toRawBits(),
                LuminaConfig.neeMaxBounce,
                worldGridFrame,
            )
            .putMat4f(feedbackReprojection)
            .putMat4f(inverseProjection.set(frame.projection).invert())
            .putVec4(cameraDelta.x(), cameraDelta.y(), cameraDelta.z(), 0f)
            .get()
    }

    private fun tracerStageMask(): Int =
        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context?.rayTracingPipelineEnabled == true) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0

    private fun recordRenderInputBarrier(commandBuffer: VkCommandBuffer) {
        val dstStages = tracerStageMask()
        commandBuffer.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or
                VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT or
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT or VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT or
                VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or dstStages,
            dstStages,
            VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                or VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                or VK10.VK_ACCESS_TRANSFER_WRITE_BIT
                or VK10.VK_ACCESS_SHADER_READ_BIT
                or VK10.VK_ACCESS_SHADER_WRITE_BIT
                or KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
            VK10.VK_ACCESS_SHADER_READ_BIT
                or VK10.VK_ACCESS_SHADER_WRITE_BIT
                or KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR,
        )
    }

    private fun recordComputeBarrier(commandBuffer: VkCommandBuffer) {
        val stages = tracerStageMask()
        commandBuffer.memoryBarrier(
            stages,
            stages,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    private fun recordGuidePublishBarrier(commandBuffer: VkCommandBuffer) = commandBuffer.memoryBarrier(
        tracerStageMask(),
        VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        VK10.VK_ACCESS_SHADER_WRITE_BIT,
        VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
    )

    private fun recordIndirectBarrier(commandBuffer: VkCommandBuffer) {
        val stages = tracerStageMask()
        commandBuffer.memoryBarrier(
            stages,
            stages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        )
    }

    override fun close() = closeResources()

    private enum class NeeAtPhase {
        BAKE, CLASS_FLUX, POWER_SUMS, POWER_TOTAL, PROXY_SUMS, GROUP_OFFSETS, PROXY_OFFSETS, SCATTER,
    }

    private class PathPipelines(context: VulkanContext) : AutoCloseable {
        private val owned = ArrayList<AutoCloseable>()
        val wave: PathWave
        val neeAtPrepare: HardwareComputePipeline
        val environment: HardwareComputePipeline
        val sky: HardwareComputePipeline
        val worldGridResolve: HardwareComputePipeline
        val primaryDepth: HardwareComputePipeline
        val specularMotion: HardwareComputePipeline
        val standalone: List<HardwareComputePipeline>

        init {
            try {
                wave = PathWave(
                    createPipeline = { shader, source -> createPipeline(context, shader, source) },
                    createRtPipeline = { owner -> HardwareRayTracingPipeline(context, owner, checkNotNull(textureArray)) },
                    barrier = ::recordComputeBarrier,
                    indirectBarrier = ::recordIndirectBarrier,
                ).also(owned::add)
                fun create(shader: String) = createPipeline(context, shader, wave.bindingOwner).also(owned::add)
                neeAtPrepare = create("nee_at_prepare").also { pipeline ->
                    NeeAtPhase.entries.forEach { pipeline.specialization = it.ordinal }
                }
                environment = create("nee_at_environment")
                sky = create("sky_cache_build")
                worldGridResolve = create("world_grid_resolve").also { pipeline ->
                    pipeline.specialization = 0
                    pipeline.specialization = 1
                    pipeline.specialization = 2
                }
                primaryDepth = create("primary_depth")
                specularMotion = create("path_specular_motion")
                standalone = listOf(
                    neeAtPrepare, environment, sky, worldGridResolve, primaryDepth, specularMotion,
                )
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }

        override fun close() {
            owned.asReversed().forEach(AutoCloseable::close)
            owned.clear()
        }
    }

    private fun createPipeline(context: VulkanContext, shader: String, bindingSource: HardwareComputePipeline? = null) =
        HardwareComputePipeline(
            context = context,
            shaderResource = "assets/lumina/shaders/$shader.spv",
            descriptorCount = PathTraceLayout.DESCRIPTOR_COUNT,
            tlasBinding = 5,
            geometryTableBinding = 7,
            extraStorageBufferBindings = PathTraceLayout.STORAGE_BINDINGS,
            omittedBindings = PathTraceLayout.OMITTED_BINDINGS,
            bindingSource = bindingSource,
            textureArray = checkNotNull(textureArray),
        )

    private fun closeResources() {
        awaitBackgroundCompile()
        context?.let {
            it.waitForDeviceIdle()
            it.completeAfterDeviceIdle()
        }
        releaseWorldResources()
        pathPipelines?.close()
        pathPipelines = null
        textureArray?.close()
        textureArray = null
        materialTextures = emptyList()
        exposureMeter?.close()
        exposureMeter = null
        tonemapPass?.close()
        tonemapPass = null
        pathOutput = null
        guideOutputs = emptyMap()
        settingsScratch?.let { MemoryUtil.memFree(it) }
        settingsScratch = null
        context = null
        lastShaderDir = null
        shaderOverrides.clear()
    }
}

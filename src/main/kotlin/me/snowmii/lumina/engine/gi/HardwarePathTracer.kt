package me.snowmii.lumina.engine.gi

import me.snowmii.dlss.api.RayReconstructionGuides
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.setting.DebugView
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.ReflectionGuideMode
import me.snowmii.lumina.setting.ReliefMode
import me.snowmii.lumina.setting.SubsurfaceMode
import me.snowmii.lumina.setting.WaterNormalMode
import me.snowmii.lumina.engine.water.WaveSpectrum
import me.snowmii.lumina.debug.GpuCaptureSettings
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.engine.HardwareComputePipeline
import me.snowmii.lumina.engine.HardwareRayTracingPipeline
import me.snowmii.lumina.engine.SpirvShader
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.frame.Skylight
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
import org.joml.Matrix4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.math.roundToInt

internal const val NEE_AT_MODE = 1
internal const val RR_GUIDES_MODE = 2
internal const val REFLECTION_ALWAYS_MODE = 4
internal const val NO_BOUNCES_MODE = 512
internal const val BOUNCE_NEE_MODE = 1024
internal const val MULTI_SAMPLE_MODE = 4096
internal const val RELIEF_MODE = 1 shl 14
internal const val DEBUG_MODE = 1 shl 16
internal const val DEPTH_ONLY_MODE = 1 shl 17

object HardwarePathTracer : AutoCloseable {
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
    private var materialTextures = emptyList<ImageBinding>()
    private val extraStorageMap = HashMap<Int, StorageBufferBinding>(8)
    private val storageGuidesMap = HashMap<Int, ImageBinding>(8)
    private val inverseProjection = Matrix4f()
    private val identityMatrix = Matrix4f()

    fun install() {
        VulkanContext.onRegistered { registered ->
            runCatching {
                closeResources()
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

    /**
     * Builds, on background threads, the path-wave pipelines for every spec the current settings can reach,
     * so neither joining a world nor the first NEE-AT light catalog stalls a frame on pipeline creation.
     * Render thread only.
     */
    fun precompileForConfig() {
        val wave = pathPipelines?.wave ?: return
        val bounces = LuminaConfig.maxBounces
        val lightChoices = if (LuminaConfig.neeAt) listOf(false, true) else listOf(false)
        val specs = lightChoices.flatMap { lights ->
            listOf(false, true).map { rrGuides -> pathSpec(lights, rrGuides, bounces) }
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

    private fun pathSpec(lights: Boolean, rrGuides: Boolean, bounces: Int): Int =
        (if (lights) NEE_AT_MODE else 0) or
            (if (rrGuides) RR_GUIDES_MODE else 0) or
            (if (bounces <= 0) NO_BOUNCES_MODE else 0) or
            (if (lights && bounces > 0 && LuminaConfig.neeMaxBounce > 0) BOUNCE_NEE_MODE else 0) or
            (if (LuminaConfig.samplesPerPixel > 1 || LuminaConfig.referenceMode) MULTI_SAMPLE_MODE else 0) or
            (if (LuminaConfig.reflectionGuides == ReflectionGuideMode.ALWAYS) REFLECTION_ALWAYS_MODE else 0) or
            (if (LuminaConfig.reliefMode != ReliefMode.OFF) RELIEF_MODE else 0)

    @JvmStatic
    fun clearTexturesAfterAtlasDrain() {
        textureArray?.clearAfterCompletion()
        materialTextures = emptyList()
    }

    internal fun prepareTextureArray(blockAtlas: GpuTextureView): TracerTextureArray? =
        textureArray?.also { it.setBlockAtlas(blockAtlas) }

    internal fun textureCapacity(): Int = textureArray?.capacity ?: 0
    internal fun textureUsed(): Int = textureArray?.usedCount ?: 0

    @JvmStatic
    fun textureViewClosed() {
        textureArray?.noteViewClosed()
    }

    fun resetReference() { state?.reference?.invalidate() }
    fun referenceSamples(): Int = state?.reference?.progress?.samples ?: 0
    internal val serActive: Boolean get() = pathPipelines?.wave?.serActive == true

    internal fun bounceStepTotals(): BounceStepTiming.Totals? = state?.bounceSteps?.totals

    fun pollExposure() { exposureMeter?.poll() }

    internal fun pollRadiance(): Pair<RadianceReadback.Frame, Pair<Int, Int>>? {
        val readback = radianceReadback ?: return null
        return readback.poll()?.let { it to readback.size() }
    }

    internal fun discardRadiance() { radianceReadback?.discardCompleted() }

    internal fun discardGuides() {
        lastDirectGuides = null
    }

    fun invalidate() {
        discardGuides()
        state?.invalidate()
    }

    internal fun releaseWorldResources() {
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
        val swapped = (active.standalone + active.wave.shaders).mapNotNull { swapShader(it, directory) }
        lastShaderDir = directory
        logger.info("Shaders reloaded from {}: {}", directory ?: "classpath", swapped)
    }

    private fun swapShader(shader: SpirvShader, directory: Path?): String? {
        val name = shader.shaderResource.substringAfterLast('/')
        val override = directory?.resolve(name)?.takeIf { Files.isRegularFile(it) }
        if (override == null && name !in shaderOverrides) return null
        val bytes = if (override == null) {
            checkNotNull(javaClass.classLoader.getResourceAsStream(shader.shaderResource)).use { it.readAllBytes() }
        } else Files.readAllBytes(override)
        shader.reloadSpirv(bytes)
        if (override == null) shaderOverrides.remove(name) else shaderOverrides.add(name)
        return name
    }

    @JvmStatic
    fun copyOverlayDepth(targetDepth: GpuTextureView, jitterUvX: Float = 0f, jitterUvY: Float = 0f): Boolean {
        val activeContext = context ?: return false
        val source = overlayDepthImage ?: return false
        return copyTracedDepth(activeContext, source, targetDepth, jitterUvX, jitterUvY)
    }

    private var skipReason: String? = null

    fun skipFrame(reason: String): Boolean {
        if (reason != skipReason) logger.info("Not path tracing: {}", reason)
        skipReason = reason
        return false
    }

    fun render(
        frame: PathTraceFrame,
        overlayDepth: Boolean = false,
        captureRadiance: Boolean = false,
        onRendered: ((Int, Int) -> Unit)? = null,
    ): Boolean {
        overlayDepthImage = null
        val size = "${frame.width}x${frame.height}"
        if (frame.width <= 0 || frame.height <= 0) return skipFrame("empty $size frame")
        val activeContext = context ?: return skipFrame("path tracer is not initialized")
        if (!PathTraceState.fitsPrimaryHits(frame.width, frame.height, activeContext.maxStorageBufferRange)) {
            return skipFrame("primary hits for $size exceed maxStorageBufferRange ${activeContext.maxStorageBufferRange}")
        }
        val active = pathPipelines ?: return skipFrame("path pipelines are not created")
        val wave = active.wave
        if (2L * frame.width.toLong() * frame.height > wave.maxDispatchPixels) {
            return skipFrame("$size exceeds the ${wave.maxDispatchPixels}-pixel dispatch limit")
        }
        val bindingOwner = wave.bindingOwner
        val output = pathOutput ?: return skipFrame("path output is not created")
        val referenceTarget = LuminaConfig.referenceSamples.takeIf { LuminaConfig.referenceMode }
        val accelerationBindings = TerrainAccel.bindingsFor(activeContext)
            ?: return skipFrame("acceleration structures are not ready")
        return try {
            if (frame.anchorVersion != accelerationBindings.anchorVersion) return skipFrame("world anchor moved this frame")
            runCatching {
                val activeState = state ?: PathTraceState(activeContext).also { state = it }
                val accumulation = if (referenceTarget != null) {
                    activeState.reference.prepare(frame)
                } else {
                    activeState.reference.release()
                    activeState.unusedStorage.handle()
                }
                val referenceComplete = referenceTarget != null && activeState.reference.progress.samplesThisFrame(referenceTarget) == 0
                val debugView = LuminaConfig.debugView.replacesShading
                val lights = if (referenceComplete || debugView) null else activeState.lightsForFrame(LuminaConfig.neeAt)
                if (radianceReadback == null) radianceReadback = RadianceReadback(activeContext)
                val commandBuffer = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_COMMAND).use {
                    activeContext.allocateRecordingCommandBuffer()
                }
                val rrGuides = frame.specularReprojection != null
                val skyChanged = frame.skylight != activeState.skylight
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
                    return@runCatching skipFrame("the scene has no instances yet")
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
                        extraStorageMap[PathTraceLayout.STEP_TIMING_BINDING] =
                            StorageBufferBinding(activeState.bounceSteps?.handle() ?: activeState.unusedStorage.handle())
                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_GI_PREP).use {
                            if (!referenceComplete) LuminaFrameProfiler.captureGpu(commandBuffer, "g-proxy-clear") {
                                accelerationBindings.clearProxyRequests(commandBuffer)
                            }
                            worldGrid.prepare(commandBuffer, frame.neeAtScene.editedSections)
                            activeState.bounceSteps?.clearOnce(commandBuffer)
                            if (LuminaConfig.waterNormal == WaterNormalMode.NOISE) {
                                activeState.waterWaves.record(commandBuffer, frame.waveTicks)
                            }
                            prepareFrameBindings(frame, activeState, commandBuffer, lights, skyChanged)
                        }
                        MemoryStack.stackPush().use { stack ->
                            bindingOwner.writeSettings(buildSettings(
                                stack.malloc(HardwareComputePipeline.SETTINGS_SIZE),
                                frame, lights != null, depthNeeded && !rrGuides,
                                activeState.reference.progress, referenceTarget,
                            ))
                        }
                        updateBindings(bindingOwner, storageOutput, accelerationBindings, storageGuides)
                        val bounceLimit = if (debugView || frame.maxBounces <= 0) 0
                            else frame.maxBounces
                        val pathSpec = pathSpec(lights != null, rrGuides, bounceLimit)
                        val samples = if (pathSpec and MULTI_SAMPLE_MODE != 0) {
                            referenceTarget?.let(activeState.reference.progress::samplesThisFrame) ?: frame.samplesPerPixel
                        } else 1
                        val waveFrame = PathWaveFrame(frame.width, frame.height, pathSpec)
                        wave.precompile(listOf(pathSpec))
                        wave.useSettingsOf(bindingOwner)

                        if (skyChanged) recordSkyCache(commandBuffer, active.sky, bindingOwner)
                        if (!referenceComplete) {
                            activeState.recordQueueReset(commandBuffer)
                            wave.traceCamera(commandBuffer, waveFrame, sample = 0)
                        } else if (refreshReferenceDepth) {
                            wave.traceDepthOnly(commandBuffer, waveFrame)
                        }

                        if (lights != null && !referenceComplete) {
                            recordNeeAt(commandBuffer, active, bindingOwner, lights, activeContext.maxComputeWorkGroupCountX)
                        }
                        fun runWorldGrid(phase: WorldGridPhase, entries: Int) {
                            active.worldGridResolve.specialization = phase.ordinal
                            active.worldGridResolve.dispatchGroups(
                                commandBuffer, entries / WorldGrid.RESOLVE_GROUP_SIZE, 1, phase = worldGrid.frame,
                            )
                            recordComputeBarrier(commandBuffer)
                        }
                        if (!referenceComplete && !debugView) {
                            LuminaFrameProfiler.gpu(commandBuffer, "g-world-grid-resize").use {
                                active.worldGridResolve.useSettingsOf(bindingOwner)
                                runWorldGrid(WorldGridPhase.RESIZE, WorldGrid.CELLS)
                                runWorldGrid(WorldGridPhase.MERGE, WorldGrid.CELLS)
                            }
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
                                            wave.tracePrimaryShadow(
                                                commandBuffer, waveFrame,
                                                activeState.shadowDispatchArgsBuffer(), activeState.primaryShadowArgsOffset(),
                                            )
                                            wave.traceBounceHops(
                                                commandBuffer, waveFrame, sample, bounceLimit, activeState::hopTraceArgsAddress,
                                            )
                                        }
                                    }
                                }
                                if (!debugView && bounceLimit > 0 && LuminaConfig.debugView == DebugView.OFF) {
                                    wave.resolve(commandBuffer, waveFrame)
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
                            runWorldGrid(WorldGridPhase.BUCKETS, WorldGrid.BUCKETS)
                            if (!debugView) runWorldGrid(WorldGridPhase.MERGE, WorldGrid.CELLS)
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
                            output.copyTo(commandBuffer, requireBinding(frame.output))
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
                activeState.skylight = frame.skylight
                if (referenceTarget != null) activeState.reference.progress.submitted(referenceTarget)
                exposureMeter?.submitted(token)
                radianceReadback?.submitted(token)
                activeState.bounceSteps?.submitted(token)
                skipReason = null
                true
            }.onFailure { error ->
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
        val surfaces = lights.surfaceUpdateRequired && lights.lightCount > 0
        val bake = surfaces || lights.tableCount > 0
        if (!lights.environmentUpdateRequired && !bake) return
        val prepare = active.neeAtPrepare
        prepare.useSettingsOf(bindingOwner)
        fun run(phase: NeeAtPhase, groups: Int) {
            if (groups == 0) return
            val rows = Math.toIntExact((groups + maxGroupsPerRow - 1) / maxGroupsPerRow)
            val columns = (groups + rows - 1) / rows
            prepare.specialization = phase.ordinal
            prepare.dispatchGroups(commandBuffer, columns, rows, phase.ordinal)
            recordComputeBarrier(commandBuffer)
        }
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_NEE_AT).use {
            if (lights.environmentUpdateRequired) LuminaFrameProfiler.gpu(commandBuffer, "g-nee-environment").use {
                run(NeeAtPhase.ENVIRONMENT, 1)
            }
            if (bake) LuminaFrameProfiler.gpu(commandBuffer, "g-nee-bake").use {
                run(NeeAtPhase.BAKE, lights.tableCount)
                if (surfaces) {
                    val groups = neeAtGroups(lights.lightCount)
                    run(NeeAtPhase.CLASS_FLUX, lights.dirtyLightCount)
                    run(NeeAtPhase.WEIGHT_SUMS, groups)
                    run(NeeAtPhase.GROUP_OFFSETS, 1)
                    run(NeeAtPhase.WEIGHT_OFFSETS, groups)
                }
            }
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

    private fun prepareFrameBindings(
        frame: PathTraceFrame, activeState: PathTraceState, commandBuffer: VkCommandBuffer,
        lights: NeeAtLights?, skyChanged: Boolean,
    ) {
        materialTextures = listOf(
            activeState.waterWaves.texture, requireBinding(frame.materialAtlas), requireBinding(frame.materialLookup),
        )
        extraStorageMap[PathTraceLayout.NEE_AT_STORAGE_BINDING] = StorageBufferBinding(
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI_LIGHTS).use { lights?.prepare(commandBuffer, frame, skyChanged) }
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
                extraTextures = materialTextures,
                extraStorageBuffers = extraStorageMap,
                extraStorageImages = storageGuides,
            )
        }
    }

    private fun buildSettings(
        buffer: ByteBuffer,
        frame: PathTraceFrame,
        neeAt: Boolean,
        overlayDepth: Boolean,
        referenceProgress: ReferenceProgress,
        referenceTarget: Int?,
    ): ByteBuffer {
        val priorSamples = if (referenceTarget != null) referenceProgress.priorSamples else -1
        val reliefDepthByte = if (LuminaConfig.reliefMode == ReliefMode.OFF) {
            0
        } else {
            val maxDepth = MAX_RELIEF_DEPTH.toDouble()
            val depth = (PbrMaterialAtlases.reliefDepth * LuminaConfig.reliefScale).coerceIn(0.0, maxDepth)
            (depth * (255.0 / maxDepth)).roundToInt().coerceIn(0, 255)
        }
        val matWidth = frame.materialAtlas.getWidth(0).coerceAtLeast(1)
        val matHeight = frame.materialAtlas.getHeight(0).coerceAtLeast(1)
        val matInfo = PbrMaterialAtlases.atlasInfo
        val invMatW = matInfo?.invAtlasWidth ?: (1f / matWidth)
        val invMatH = matInfo?.invAtlasHeight ?: (1f / matHeight)
        val matMaxLod = matInfo?.maxLod ?: (frame.materialAtlas.mipLevels() - 1).coerceAtLeast(0).toFloat()
        val gridW = matInfo?.gridWidth ?: matWidth
        val gridH = matInfo?.gridHeight ?: matHeight
        val gridShift = matInfo?.gridShift ?: 32
        val lookupW = matInfo?.lookupWidth ?: 1
        val blockW = frame.blockAtlas.getWidth(0).coerceAtLeast(1).toFloat()
        val blockH = frame.blockAtlas.getHeight(0).coerceAtLeast(1).toFloat()
        val maxBlockLod = minOf((frame.blockAtlas.mipLevels() - 1).coerceAtLeast(0).toFloat(), matMaxLod)
        return Std140Builder.intoBuffer(buffer)
            .putVec4(
                frame.accelMaxDistance.coerceAtLeast(0.001f),
                frame.maxBounces.toFloat(),
                LuminaConfig.diffuseMaxBounces.toFloat(),
                frame.transparentIor,
            )
            .putMat4f(frame.viewToWorld)
            .putMat4f(frame.projection)
            .putIVec4(frame.currentSectionX, frame.currentSectionY, frame.currentSectionZ, 0)
            .putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
            .putIVec4(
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
                    (if (LuminaConfig.irradianceCache && referenceTarget == null) 64 else 0) or
                    (if (LuminaConfig.waterNormal == WaterNormalMode.NOISE) WaveSpectrum.tileLog2 shl 16 else 0) or
                    (LuminaConfig.debugView.ordinal shl 8),
                priorSamples,
            )
            .putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, frame.mipBias)
            .putVec4(
                frame.skylight.sunDirection.x,
                frame.skylight.sunDirection.y,
                frame.skylight.sunDirection.z,
                (referenceTarget?.let(referenceProgress::samplesThisFrame)
                    ?: frame.samplesPerPixel).toFloat(),
            )
            .putVec4(
                frame.skylight.sunIntensity,
                frame.skylight.moonIntensity,
                Skylight.SUN_ANGULAR_RADIUS,
                frame.waveTicks / net.minecraft.SharedConstants.TICKS_PER_SECOND,
            )
            .putMat4f(frame.specularReprojection ?: identityMatrix)
            .putIVec4(
                if (neeAt) 1 else 0,
                LuminaConfig.cellTrainingInterval - 1,
                LuminaConfig.neeMaxBounce,
                0,
            )
            .putMat4f(inverseProjection.set(frame.projection).invert())
            .putVec4(LuminaConfig.cellTolerance.toFloat(), invMatW, invMatH, matMaxLod)
            .putIVec4(gridW, gridH, gridShift, lookupW)
            .putVec4(blockW, blockH, maxBlockLod, 0f)
            .get()
    }

    private val shaderStages: Int get() = checkNotNull(context).shaderStages

    private fun recordRenderInputBarrier(commandBuffer: VkCommandBuffer) {
        val dstStages = shaderStages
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
        commandBuffer.memoryBarrier(
            shaderStages,
            shaderStages,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    private fun recordGuidePublishBarrier(commandBuffer: VkCommandBuffer) = commandBuffer.memoryBarrier(
        shaderStages,
        VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        VK10.VK_ACCESS_SHADER_WRITE_BIT,
        VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
    )

    private fun recordIndirectBarrier(commandBuffer: VkCommandBuffer) {
        commandBuffer.memoryBarrier(
            shaderStages,
            shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        )
    }

    override fun close() = closeResources()

    private enum class NeeAtPhase {
        BAKE, CLASS_FLUX, WEIGHT_SUMS, GROUP_OFFSETS, WEIGHT_OFFSETS, ENVIRONMENT,
    }

    private enum class WorldGridPhase { BUCKETS, RESIZE, MERGE }

    private class PathPipelines(context: VulkanContext) : AutoCloseable {
        private val owned = ArrayList<AutoCloseable>()
        val wave: PathWave
        val neeAtPrepare: HardwareComputePipeline
        val sky: HardwareComputePipeline
        val worldGridResolve: HardwareComputePipeline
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
                sky = create("sky_cache_build")
                worldGridResolve = create("world_grid_resolve").also { pipeline ->
                    WorldGridPhase.entries.forEach { pipeline.specialization = it.ordinal }
                }
                specularMotion = create("path_specular_motion")
                standalone = listOf(
                    neeAtPrepare, sky, worldGridResolve, specularMotion,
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
        context = null
        lastShaderDir = null
        shaderOverrides.clear()
    }
}

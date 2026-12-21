package me.snowmii.lumina.engine.gi

import me.snowmii.dlss.api.RayReconstructionDisplay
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
import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.gi.PathTraceDescriptorSet
import me.snowmii.lumina.gi.StorageBufferBinding
import me.snowmii.lumina.frame.Skylight
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.engine.material.atlas.UNPACKED_GRID_SHIFT
import me.snowmii.lumina.engine.material.labpbr.MAX_RELIEF_DEPTH
import me.snowmii.lumina.frame.toDlss
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.imageBindingOf
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.ShaderPipeline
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

internal const val NEE_AT_MODE = 1 shl 0
internal const val RR_GUIDES_MODE = 1 shl 1
internal const val REFLECTION_ALWAYS_MODE = 1 shl 2
internal const val NO_BOUNCES_MODE = 1 shl 9
internal const val BOUNCE_NEE_MODE = 1 shl 10
internal const val MULTI_SAMPLE_MODE = 1 shl 12
internal const val RELIEF_MODE = 1 shl 14
internal const val DEBUG_MODE = 1 shl 16
internal const val DEPTH_ONLY_MODE = 1 shl 17

object HardwarePathTracer : AutoCloseable {
    private val logger = LoggerFactory.getLogger("lumina-path-tracer")
    private val profileSeed: Int? = if (System.getProperty("lumina.profile.directory") != null)
        Integer.getInteger("lumina.profile.seed") else null
    @Volatile private var context: VulkanContext? = null
    @Volatile private var state: PathTraceState? = null
    @Volatile private var textureArray: BindlessTextureRegistry? = null
    private var pathPipelines: PathPipelines? = null
    private var backgroundCompile: CompletableFuture<Void>? = null
    private var lastShaderDir: Path? = null
    private val shaderOverrides = HashSet<String>()
    private var radianceReadback: RadianceReadback? = null
    private var pathOutput: ResizableImage? = null
    private var guideOutputs: Map<Int, ResizableImage> = emptyMap()
    var lastDirectGuides: RayReconstructionGuides? = null
        private set
    var lastOverlayDepth: ImageBinding? = null
        private set
    private var renderedDepth: ImageBinding? = null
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
                val registry = BindlessTextureRegistry(
                    registered,
                    PathTraceLayout.DESCRIPTOR_COUNT - PathTraceLayout.OMITTED_BINDINGS.size,
                    TriangleRecord.FEATURE_TEXTURE_CAPACITY,
                    TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
                )
                textureArray = registry
                pathPipelines = PathPipelines(registered, registry)
                precompileForConfig()
                val outputUsage = VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT or
                    VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                val access = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT
                pathOutput = ResizableImage(
                    registered, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, outputUsage,
                    dstStage = registered.shaderStages, dstAccess = access,
                )
                guideOutputs = PathTraceLayout.GUIDE_FORMATS.mapValues { (_, format) ->
                    ResizableImage(
                        registered, format, outputUsage,
                        dstStage = registered.shaderStages, dstAccess = access,
                    )
                }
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

    internal fun prepareTextureArray(blockAtlas: GpuTextureView): BindlessTextureRegistry? =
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

    internal fun pollRadiance(): Pair<RadianceReadback.Frame, Pair<Int, Int>>? {
        val readback = radianceReadback ?: return null
        return readback.poll()?.let { it to readback.size() }
    }

    internal fun discardRadiance() { radianceReadback?.discardCompleted() }

    internal fun discardGuides() {
        lastDirectGuides = null
        lastOverlayDepth = null
    }

    fun invalidate() {
        discardGuides()
        state?.invalidate()
    }

    internal fun releaseWorldResources() {
        lastDirectGuides = null
        lastOverlayDepth = null
        renderedDepth = null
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

    private fun swapShader(shader: ShaderPipeline<*>, directory: Path?): String? {
        val name = shader.shaderResource.substringAfterLast('/')
        val override = directory?.resolve(name)?.takeIf { Files.isRegularFile(it) }
        if (override == null && name !in shaderOverrides) return null
        val bytes = if (override == null) {
            checkNotNull(javaClass.classLoader.getResourceAsStream(shader.shaderResource)).use { it.readAllBytes() }
        } else Files.readAllBytes(override)
        shader.reload(bytes)
        if (override == null) shaderOverrides.remove(name) else shaderOverrides.add(name)
        return name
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
        rrDisplay: RayReconstructionDisplay? = null,
        resetHistory: Boolean = false,
        onPostTrace: ((VkCommandBuffer, ImageBinding, Int, Int) -> Unit)? = null,
        onSubmitted: ((CompletionToken) -> Unit)? = null,
    ): Boolean {
        lastOverlayDepth = null
        if (frame.width <= 0 || frame.height <= 0) return skipFrame("empty ${frame.width}x${frame.height} frame")
        val activeContext = context ?: return skipFrame("path tracer is not initialized")
        if (!PathTraceState.fitsPrimaryHits(frame.width, frame.height, activeContext.maxStorageBufferRange)) {
            return skipFrame("primary hits for ${frame.width}x${frame.height} exceed maxStorageBufferRange ${activeContext.maxStorageBufferRange}")
        }
        val active = pathPipelines ?: return skipFrame("path pipelines are not created")
        val wave = active.wave
        if (2L * frame.width.toLong() * frame.height > wave.maxDispatchPixels) {
            return skipFrame("${frame.width}x${frame.height} exceeds the ${wave.maxDispatchPixels}-pixel dispatch limit")
        }
        val descriptors = active.descriptors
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
                val commandBuffer = FrameInstrumentation.cpu(FrameInstrumentation.Zone.GI_COMMAND).use {
                    activeContext.allocateRecordingCommandBuffer()
                }
                val rrGuides = frame.specularReprojection != null && rrDisplay != null
                val skyChanged = frame.skylight != activeState.skylight
                output.ensure(commandBuffer, frame.width, frame.height)
                val storageOutput = checkNotNull(output.binding)
                val depthNeeded = overlayDepth || lights != null
                val storageGuides = prepareGuides(commandBuffer, frame, rrGuides, depthNeeded)
                val depthImage = storageGuides.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING)
                val refreshReferenceDepth = overlayDepth && referenceComplete && renderedDepth != depthImage
                FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_INPUT).use {
                    recordRenderInputBarrier(commandBuffer)
                }
                val tlas = accelerationBindings.tlasHandle
                if (tlas == 0L) {
                    val token = activeContext.enqueueOnEngineEncoder(commandBuffer)
                    accelerationBindings.markSubmitted(token)
                    return@runCatching skipFrame("the scene has no instances yet")
                }

                if (FrameInstrumentation.isCapturing()) recordCaptureSettings(frame, rrGuides, lights != null, referenceTarget != null)

                var guides: RayReconstructionGuides? = null
                FrameInstrumentation.cpu(FrameInstrumentation.Zone.GI_DISPATCH_RECORD).use {
                    FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_GI).use {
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
                        FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_GI_PREP).use {
                            if (!referenceComplete && accelerationBindings.hasProxies) {
                                FrameInstrumentation.captureGpu(commandBuffer, "g-proxy-clear") {
                                    accelerationBindings.clearProxyRequests(commandBuffer)
                                }
                            }
                            worldGrid.prepare(commandBuffer)
                            activeState.bounceSteps?.clearOnce(commandBuffer)
                            val waterTexture = if (LuminaConfig.waterNormal == WaterNormalMode.NOISE) {
                                FrameInstrumentation.captureGpu(commandBuffer, "g-water-waves") {
                                    activeState.recordWaterTexture(commandBuffer, enabled = true, frame.waveTicks)
                                }
                            } else {
                                activeState.recordWaterTexture(commandBuffer, enabled = false, frame.waveTicks)
                            }
                            prepareFrameBindings(frame, activeState, commandBuffer, lights, skyChanged, waterTexture)
                        }
                        MemoryStack.stackPush().use { stack ->
                            descriptors.writeSettings(buildSettings(
                                stack.malloc(PathTraceDescriptorSet.SETTINGS_SIZE),
                                frame, lights != null, depthNeeded && !rrGuides,
                                activeState.reference.progress, referenceTarget,
                            ))
                        }
                        updateBindings(descriptors, storageOutput, accelerationBindings, storageGuides)
                        val bounceLimit = if (debugView || frame.maxBounces <= 0) 0
                            else frame.maxBounces
                        val pathSpec = pathSpec(lights != null, rrGuides, bounceLimit)
                        val samples = if (pathSpec and MULTI_SAMPLE_MODE != 0) {
                            referenceTarget?.let(activeState.reference.progress::samplesThisFrame) ?: frame.samplesPerPixel
                        } else 1
                        val waveFrame = PathWaveFrame(frame.width, frame.height, pathSpec)
                        wave.ensureCompiled(pathSpec)

                        if (skyChanged) recordSkyCache(commandBuffer, descriptors, active.sky)
                        if (!referenceComplete) {
                            FrameInstrumentation.captureGpu(commandBuffer, "g-queue-reset") {
                                activeState.recordQueueReset(commandBuffer)
                            }
                            wave.traceCamera(commandBuffer, waveFrame, sample = 0)
                        } else if (refreshReferenceDepth) {
                            wave.traceDepthOnly(commandBuffer, waveFrame)
                        }

                        if (lights != null && !referenceComplete) {
                            recordNeeAt(commandBuffer, active, lights, activeContext.maxComputeWorkGroupCountX)
                        }
                        fun runWorldGrid(phase: WorldGridPhase, entries: Int) {
                            descriptors.dispatchGroups(
                                commandBuffer, active.worldGridResolve, entries / WorldGrid.RESOLVE_GROUP_SIZE, 1,
                                phase = worldGrid.frame, spec = phase.ordinal,
                            )
                            recordComputeBarrier(commandBuffer)
                        }
                        if (!referenceComplete && !debugView && activeState.needsWorldGridResize(frame)) {
                            FrameInstrumentation.gpu(commandBuffer, "g-world-grid-resize").use {
                                runWorldGrid(WorldGridPhase.RESIZE, WorldGrid.CELLS)
                                runWorldGrid(WorldGridPhase.MERGE, WorldGrid.CELLS)
                            }
                        }

                        FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_PATHS).use {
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
                        if (!referenceComplete && accelerationBindings.hasProxies) {
                            FrameInstrumentation.captureGpu(commandBuffer, "g-proxy-readback") {
                                accelerationBindings.recordProxyReadback(commandBuffer)
                            }
                        }
                        if (rrGuides && !referenceComplete) {
                            FrameInstrumentation.gpu(commandBuffer, "g-specular-motion").use {
                                descriptors.dispatch(commandBuffer, active.specularMotion, frame.width, frame.height)
                            }
                        }
                        if (!referenceComplete) FrameInstrumentation.gpu(commandBuffer, "g-world-grid-resolve").use {
                            recordComputeBarrier(commandBuffer)
                            runWorldGrid(WorldGridPhase.BUCKETS, WorldGrid.BUCKETS)
                            if (!debugView) {
                                val mergePhase = if (lights == null || lights.lightRemovalOrResetRequired) {
                                    WorldGridPhase.MERGE_CHECK_ALL
                                } else {
                                    WorldGridPhase.MERGE
                                }
                                runWorldGrid(mergePhase, WorldGrid.CELLS)
                            }
                        }

                        activeState.bounceSteps?.record(commandBuffer)
                        if (captureRadiance) {
                            val readback = radianceReadback ?: RadianceReadback(activeContext).also { radianceReadback = it }
                            val guides = if (rrGuides) listOfNotNull(
                                storageGuides[PathTraceLayout.NORMAL_OUTPUT_BINDING],
                                storageGuides[PathTraceLayout.DIFFUSE_OUTPUT_BINDING],
                                storageGuides[PathTraceLayout.SPECULAR_OUTPUT_BINDING],
                            ) else emptyList()
                            readback.record(commandBuffer, listOf(storageOutput) + guides, frame.width, frame.height)
                        }

                        if (onPostTrace != null) {
                            onPostTrace(commandBuffer, storageOutput, frame.width, frame.height)
                        }

                        guides = if (rrGuides) publishGuides(commandBuffer, storageOutput, storageGuides, checkNotNull(rrDisplay), resetHistory) else null
                    }
                }
                val token = FrameInstrumentation.cpu(FrameInstrumentation.Zone.GI_SUBMIT).use {
                    activeContext.enqueueOnEngineEncoder(commandBuffer)
                }
                lastDirectGuides = guides
                if (!referenceComplete) renderedDepth = depthImage.takeIf { rrGuides || overlayDepth }
                if (refreshReferenceDepth) renderedDepth = depthImage
                if (overlayDepth) lastOverlayDepth = renderedDepth
                onRendered?.invoke(frame.width, frame.height)
                accelerationBindings.markSubmitted(token)
                lights?.submitted(token)
                activeState.skylight = frame.skylight
                if (referenceTarget != null) activeState.reference.progress.submitted(referenceTarget)
                onSubmitted?.invoke(token)
                radianceReadback?.submitted(token)
                activeState.bounceSteps?.submitted(token)
                skipReason = null
                true
            }.onFailure { error ->
                        state?.invalidate()
                renderedDepth = null
                lastOverlayDepth = null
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
            storageGuidesMap[bindingId] = if (needed) {
                guide.ensure(commandBuffer, frame.width, frame.height)
                checkNotNull(guide.binding)
            } else {
                guide.bindingOrCreateDummy(commandBuffer)
            }
        }
        return storageGuidesMap
    }

    private fun recordCaptureSettings(frame: PathTraceFrame, rrGuides: Boolean, neeAt: Boolean, referenceMode: Boolean) {
        FrameInstrumentation.recordSettings(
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

    private fun recordSkyCache(commandBuffer: VkCommandBuffer, descriptors: PathTraceDescriptorSet, sky: ComputePipeline) =
        FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_SKY_CACHE).use {
            descriptors.dispatchGroups(commandBuffer, sky, PathTraceLayout.SKY_CACHE_GROUPS_X, PathTraceLayout.SKY_CACHE_GROUPS_Y)
            recordComputeBarrier(commandBuffer)
        }

    private fun recordNeeAt(
        commandBuffer: VkCommandBuffer, active: PathPipelines,
        lights: NeeAtLights, maxGroupsPerRow: Long,
    ) {
        val surfaces = lights.surfaceUpdateRequired && lights.lightCount > 0
        val bake = surfaces || lights.tableCount > 0
        if (!lights.environmentUpdateRequired && !bake) return
        val prepare = active.neeAtPrepare
        fun run(phase: NeeAtPhase, groups: Int) {
            if (groups == 0) return
            val rows = Math.toIntExact((groups + maxGroupsPerRow - 1) / maxGroupsPerRow)
            val columns = (groups + rows - 1) / rows
            active.descriptors.dispatchGroups(commandBuffer, prepare, columns, rows, phase.ordinal, spec = phase.ordinal)
            recordComputeBarrier(commandBuffer)
        }
        FrameInstrumentation.gpu(commandBuffer, FrameInstrumentation.Zone.GPU_NEE_AT).use {
            if (lights.environmentUpdateRequired) FrameInstrumentation.gpu(commandBuffer, "g-nee-environment").use {
                run(NeeAtPhase.ENVIRONMENT, 1)
            }
            if (bake) FrameInstrumentation.gpu(commandBuffer, "g-nee-bake").use {
                if (lights.tableCount > 0) FrameInstrumentation.captureGpu(commandBuffer, "g-nee-bake-pixels") {
                    run(NeeAtPhase.BAKE, lights.tableCount)
                }
                if (surfaces) {
                    val groups = neeAtGroups(lights.lightCount)
                    if (lights.dirtyLightCount > 0) FrameInstrumentation.captureGpu(commandBuffer, "g-nee-class-flux") {
                        run(NeeAtPhase.CLASS_FLUX, neeAtGroups(lights.dirtyLightCount))
                    }
                    FrameInstrumentation.captureGpu(commandBuffer, "g-nee-weights") {
                        run(NeeAtPhase.WEIGHT_SUMS, groups)
                        run(NeeAtPhase.GROUP_OFFSETS, 1)
                        run(NeeAtPhase.WEIGHT_OFFSETS, groups)
                        if (lights.dirtySectionCount > 0) run(NeeAtPhase.SECTION_WEIGHTS, lights.dirtySectionCount)
                    }
                }
            }
        }
    }

    private fun publishGuides(
        commandBuffer: VkCommandBuffer,
        noisyColor: ImageBinding,
        guides: Map<Int, ImageBinding>,
        rrDisplay: RayReconstructionDisplay,
        resetHistory: Boolean,
    ): RayReconstructionGuides {
        recordGuidePublishBarrier(commandBuffer)
        return RayReconstructionGuides(
            noisyColor = noisyColor.toDlss(),
            diffuseAlbedo = guides.getValue(PathTraceLayout.DIFFUSE_OUTPUT_BINDING).toDlss(),
            specularAlbedo = guides.getValue(PathTraceLayout.SPECULAR_OUTPUT_BINDING).toDlss(),
            normalRoughness = guides.getValue(PathTraceLayout.NORMAL_OUTPUT_BINDING).toDlss(),
            display = rrDisplay,
            resetHistory = resetHistory,
            depth = guides.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING).toDlss(),
            specularMotion = guides.getValue(PathTraceLayout.SPECULAR_MOTION_OUTPUT_BINDING).toDlss(),
            biasCurrentColor = guides.getValue(PathTraceLayout.BIAS_CURRENT_COLOR_OUTPUT_BINDING).toDlss(),
            ownsDisplayOutput = true,
        )
    }

    private fun prepareFrameBindings(
        frame: PathTraceFrame, activeState: PathTraceState, commandBuffer: VkCommandBuffer,
        lights: NeeAtLights?, skyChanged: Boolean, waterTexture: ImageBinding,
    ) {
        materialTextures = listOf(
            waterTexture, requireBinding(frame.materialAtlas), requireBinding(frame.materialLookup),
        )
        extraStorageMap[PathTraceLayout.NEE_AT_STORAGE_BINDING] = StorageBufferBinding(
            FrameInstrumentation.cpu(FrameInstrumentation.Zone.GI_LIGHTS).use { lights?.prepare(commandBuffer, frame, skyChanged) }
                ?: activeState.unusedStorage.handle()
        )
    }

    private fun requireBinding(view: GpuTextureView?): ImageBinding =
        imageBindingOf(view) ?: error("Vulkan image binding required for hardware ray tracing")

    private fun updateBindings(
        descriptors: PathTraceDescriptorSet,
        storageOutput: ImageBinding,
        accelerationBindings: TerrainAccel.Bindings,
        storageGuides: Map<Int, ImageBinding>,
    ) {
        FrameInstrumentation.cpu(FrameInstrumentation.Zone.GI_BINDINGS).use {
            descriptors.updateFrameBindings(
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
        val gridShift = matInfo?.gridShift ?: UNPACKED_GRID_SHIFT
        val lookupW = 0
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
            .putVec4(LuminaConfig.cacheTolerance.toFloat(), invMatW, invMatH, matMaxLod)
            .putIVec4(gridW, gridH, gridShift, lookupW)
            .putVec4(blockW, blockH, maxBlockLod, LuminaConfig.globalDiscoveryFloor.toFloat())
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
        BAKE, CLASS_FLUX, WEIGHT_SUMS, GROUP_OFFSETS, WEIGHT_OFFSETS, ENVIRONMENT, SECTION_WEIGHTS,
    }

    private enum class WorldGridPhase { BUCKETS, RESIZE, MERGE, MERGE_CHECK_ALL }

    private class PathPipelines(context: VulkanContext, textureArray: BindlessTextureRegistry) : AutoCloseable {
        private val owned = ArrayList<AutoCloseable>()
        val descriptors: PathTraceDescriptorSet
        val wave: PathWave
        val neeAtPrepare: ComputePipeline
        val sky: ComputePipeline
        val worldGridResolve: ComputePipeline
        val specularMotion: ComputePipeline
        val standalone: List<ComputePipeline>

        init {
            try {
                descriptors = PathTraceLayout.createDescriptorSet(context, textureArray.layout) { textureArray.set }
                    .also(owned::add)
                wave = PathWave(
                    context = context,
                    descriptors = descriptors,
                    barrier = ::recordComputeBarrier,
                    indirectBarrier = ::recordIndirectBarrier,
                ).also(owned::add)
                fun create(shader: String) = descriptors.createCompute("assets/lumina/shaders/$shader.spv").also(owned::add)
                neeAtPrepare = create("nee_at_prepare").also { pipeline ->
                    NeeAtPhase.entries.forEach { pipeline.compile(it.ordinal) }
                }
                sky = create("sky_cache_build")
                worldGridResolve = create("world_grid_resolve").also { pipeline ->
                    WorldGridPhase.entries.forEach { pipeline.compile(it.ordinal) }
                }
                specularMotion = create("path_specular_motion")
                standalone = listOf(neeAtPrepare, sky, worldGridResolve, specularMotion)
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
        pathOutput = null
        guideOutputs = emptyMap()
        context = null
        lastShaderDir = null
        shaderOverrides.clear()
    }
}

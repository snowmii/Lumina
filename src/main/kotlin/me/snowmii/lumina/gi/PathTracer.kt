package me.snowmii.lumina.gi

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.dlss.api.RayReconstructionDisplay
import me.snowmii.dlss.api.RayReconstructionGuides
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.MAX_RELIEF_DEPTH
import me.snowmii.lumina.materials.UNPACKED_GRID_SHIFT
import me.snowmii.lumina.scene.SceneAccel
import me.snowmii.lumina.setting.DebugView
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.ReflectionGuideMode
import me.snowmii.lumina.setting.ReliefMode
import me.snowmii.lumina.setting.SubsurfaceMode
import me.snowmii.lumina.setting.WaterNormalMode
import me.snowmii.lumina.vk.BindlessTextureRegistry
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.commands.imageBindingOf
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.RayGenPipeline
import net.minecraft.SharedConstants
import org.joml.Matrix4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import kotlin.math.roundToInt
import me.snowmii.dlss.api.ImageBinding as DlssImageBinding

class PathTracer : AutoCloseable {
    private enum class NeeAtPhase {
        BAKE, CLASS_FLUX, WEIGHT_SUMS, GROUP_OFFSETS, WEIGHT_OFFSETS, ENVIRONMENT, SECTION_WEIGHTS, ENVIRONMENT_TOTAL,
    }
    private enum class WorldGridPhase { BUCKETS, MERGE, CHECK_LAMPS }

    private class WaveStep(val pipeline: ComputePipeline, val specMask: Int)

    private class Pipelines(context: VulkanContext, val descriptors: PathTraceDescriptorSet) : AutoCloseable {
        val sky = descriptors.createCompute("assets/lumina/shaders/sky_cache_build.spv")
        val neeAtPrepare = descriptors.createCompute("assets/lumina/shaders/nee_at_prepare.spv")
        val worldGridResolve = descriptors.createCompute("assets/lumina/shaders/world_grid_resolve.spv")
        val irradianceCacheUpdate = descriptors.createCompute("assets/lumina/shaders/irradiance_cache_update.spv")
        val specularMotion = descriptors.createCompute("assets/lumina/shaders/path_specular_motion.spv")
        val camera = WaveStep(
            descriptors.createCompute("assets/lumina/shaders/path_camera.spv"),
            MODE_RR_GUIDES or MODE_REFLECTION_ALWAYS or MODE_NO_BOUNCES or MODE_MULTI_SAMPLE or MODE_RELIEF or MODE_DEPTH_ONLY,
        )
        val primary = WaveStep(
            descriptors.createCompute("assets/lumina/shaders/path_primary.spv"),
            MODE_NEE or MODE_RR_GUIDES or MODE_NO_BOUNCES or MODE_MULTI_SAMPLE or MODE_DEBUG,
        )
        val shadow = WaveStep(descriptors.createCompute("assets/lumina/shaders/path_shadow.spv"), 0)
        val bounceNee = WaveStep(descriptors.createCompute("assets/lumina/shaders/path_bounce_nee.spv"), MODE_NEE)
        val resolve = WaveStep(descriptors.createCompute("assets/lumina/shaders/path_resolve.spv"), MODE_MULTI_SAMPLE)
        val serActive = context.invocationReorderEnabled && System.getProperty(
            "lumina.ser",
            "true",
        ) != "false" && System.getenv("LUMINA_SER") != "0"
        val rt: RayGenPipeline = descriptors.createRayGen(selectBounceShader(serActive), RT_SPEC_MASK)
        val rtTail: RayGenPipeline = descriptors.createRayGen("assets/lumina/shaders/path_bounce_tail_rgen.spv", RT_TAIL_SPEC_MASK)
        val standalone = listOf(sky, neeAtPrepare, worldGridResolve, irradianceCacheUpdate, specularMotion)
        val steps = listOf(camera, primary, shadow, bounceNee, resolve)

        fun ensureCompiled(spec: Int) {
            val builds = ArrayList<() -> Unit>()
            for (s in steps) {
                val masked = spec and s.specMask
                if (!s.pipeline.isCompiled(masked)) builds += { s.pipeline.compile(masked) }
            }
            if (!rt.isCompiled(spec)) builds += { rt.compile(spec) }
            val tailSpec = spec and RT_TAIL_SPEC_MASK
            if (!rtTail.isCompiled(tailSpec)) builds += { rtTail.compile(tailSpec) }
            if (builds.isNotEmpty()) builds.parallelStream().forEach { it() }
        }

        override fun close() {
            rtTail.close()
            rt.close()
            steps.asReversed().forEach { it.pipeline.close() }
            standalone.asReversed().forEach { it.close() }
            descriptors.close()
        }
    }

    private var context: VulkanContext? = null
    private var pipelines: Pipelines? = null
    private var state: PathTraceState? = null
    private var pathOutput: ResizableImage? = null
    private val guideOutputs = HashMap<Int, ResizableImage>(PathTraceLayout.GUIDE_FORMATS.size)
    private var radianceReadback: RadianceReadback? = null
    private var lastOverlayDepth: ImageBinding? = null
    private var renderedDepth: ImageBinding? = null
    private var precompile: CompletableFuture<Void>? = null
    private var radianceRequested = false
    private val extraStorageMap = HashMap<Int, StorageBufferBinding>(8)
    private val storageGuidesMap = HashMap<Int, ImageBinding>(8)
    private val inverseProjection = Matrix4f()
    private val identityMatrix = Matrix4f()
    private var skipReason: String? = null
    val activeOverlayDepth: ImageBinding? get() = lastOverlayDepth

    fun initialize(context: VulkanContext, textureSetLayout: Long, textureSet: () -> Long) {
        this.context = context
        val descriptors = PathTraceDescriptorSet(context, textureSetLayout, textureSet)
        val created = try {
            Pipelines(context, descriptors)
        } catch (t: Throwable) {
            descriptors.close(); throw t
        }
        pipelines = created
        pathOutput = ResizableImage(context, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, OUTPUT_USAGE)
        PathTraceLayout.GUIDE_FORMATS.forEach { (b, fmt) -> guideOutputs[b] = ResizableImage(context, fmt, OUTPUT_USAGE) }
        val active = pathSpec(nee = LuminaConfig.neeAt, rrGuides = true, bounceLimit = LuminaConfig.maxBounces, isRef = false)
        val extra = (if (LuminaConfig.reliefMode != ReliefMode.OFF) MODE_RELIEF else 0) or
            (if (LuminaConfig.reflectionGuides == ReflectionGuideMode.ALWAYS) MODE_REFLECTION_ALWAYS else 0)
        val specs = linkedSetOf(
            active,
            active and MODE_RR_GUIDES.inv(),
            MODE_NEE or extra,
            MODE_NEE or MODE_BOUNCE_NEE or extra,
            MODE_NEE or MODE_RR_GUIDES or extra,
            MODE_NEE or MODE_BOUNCE_NEE or MODE_RR_GUIDES or extra,
        )
        precompile = CompletableFuture.runAsync { runCatching { specs.forEach(created::ensureCompiled) } }
    }

    fun requestRadiance() {
        radianceRequested = true
    }

    fun pollRadiance(): List<RadianceReadback.Image>? =
        radianceReadback?.poll()?.also { radianceReadback?.close(); radianceReadback = null }

    fun bounceStepTotals(): BounceStepTiming.Totals? = state?.bounceSteps?.totals
    fun referenceSamples(): Int = state?.reference?.progress?.samples ?: 0
    fun invalidateWorld() {
        state?.invalidate(); lastOverlayDepth = null; renderedDepth = null
    }

    fun releaseWorldResources() {
        lastOverlayDepth = null; renderedDepth = null
        radianceRequested = false
        val ctx = context ?: return
        pathOutput?.retire(); guideOutputs.values.forEach(ResizableImage::retire)
        listOfNotNull(radianceReadback, state).forEach { ctx.retire(ctx.lastSubmittedToken(), it::close) }
        radianceReadback = null; state = null
    }

    fun render(
        sceneAccel: SceneAccel,
        frame: PathTraceFrame,
        overlayDepth: Boolean = false,
        rrDisplay: RayReconstructionDisplay? = null,
        resetHistory: Boolean = false,
        onPostTrace: ((VkCommandBuffer, PathTraceOutput) -> Unit)? = null,
        onSubmitted: ((CompletionToken) -> Unit)? = null,
    ): Boolean {
        lastOverlayDepth = null
        if (frame.width <= 0 || frame.height <= 0) return skip("empty ${frame.width}x${frame.height}")
        val ctx = context ?: return skip("not initialized")
        if (!PathTraceState.fitsPrimaryHits(
                frame.width,
                frame.height,
                ctx.maxStorageBufferRange,
            )
        ) return skip("primary hits exceed maxStorageBufferRange")
        val active = pipelines ?: return skip("pipelines missing")
        if (2L * frame.width.toLong() * frame.height > active.rt.maxDispatchWidth) return skip("exceeds RT dispatch limit")
        val output = pathOutput ?: return skip("output missing")
        val accel = sceneAccel.bindings() ?: return skip("acceleration structures not ready")
        return runCatching {
            val st = state ?: PathTraceState(ctx).also { state = it }
            val refTarget = LuminaConfig.referenceSamples.takeIf { LuminaConfig.referenceMode }
            val accum =
                if (refTarget != null) st.reference.prepare(frame) else st.reference.release().let { st.unusedStorage.handle() }
            val refComplete = refTarget != null && st.reference.progress.samplesThisFrame(refTarget) == 0
            val debugView = LuminaConfig.debugView.replacesShading
            val lights = if (refComplete || debugView) null else st.lightsForFrame(LuminaConfig.neeAt)
            val cmd = ctx.allocateRecordingCommandBuffer()
            val rrGuides = frame.specularReprojection != null && rrDisplay != null
            val skyChanged = st.lastSky != frame.sky
            output.ensure(cmd, frame.width, frame.height)
            val color = checkNotNull(output.binding)
            val depthNeeded = overlayDepth || lights != null
            val guidesMap = prepareGuides(cmd, frame, rrGuides, depthNeeded)
            val depthImg = guidesMap.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING)
            val refreshRefDepth = overlayDepth && refComplete && renderedDepth != depthImg
            inputBarrier(cmd, ctx.shaderStages)
            if (accel.tlasHandle == 0L) {
                val tok = ctx.enqueueOnEngineEncoder(cmd)
                accel.markSubmitted(tok)
                return@runCatching skip("no instances")
            }

            extraStorageMap[PathTraceLayout.ACCUMULATION_BINDING] = StorageBufferBinding(accum)
            extraStorageMap[PathTraceLayout.PROXY_REQUEST_BINDING] =
                StorageBufferBinding(accel.proxyRequestBufferHandle, 0L, accel.proxyRequestSizeBytes)
            extraStorageMap[PathTraceLayout.SKY_CACHE_BINDING] = StorageBufferBinding(st.skyCache.handle())
            extraStorageMap[PathTraceLayout.WORLD_GRID_BINDING] = StorageBufferBinding(st.worldGrid.handle)
            extraStorageMap[PathTraceLayout.IRRADIANCE_CACHE_BINDING] = StorageBufferBinding(st.irradianceCache.handle)
            extraStorageMap[PathTraceLayout.PRIMARY_HIT_BINDING] =
                StorageBufferBinding(st.primaryHits(frame.width, frame.height))
            extraStorageMap[PathTraceLayout.STEP_TIMING_BINDING] =
                StorageBufferBinding(st.bounceSteps?.handle() ?: st.unusedStorage.handle())
            val findsSections = accel.hasProxies && (refTarget == null || st.reference.progress.priorSamples < 0)
            if (findsSections) accel.clearProxyRequests(cmd)
            st.worldGrid.prepare(cmd)
            st.irradianceCache.prepare(cmd)
            st.bounceSteps?.clearOnce(cmd)
            extraStorageMap[PathTraceLayout.NEE_AT_STORAGE_BINDING] =
                StorageBufferBinding(
                    FrameInstrumentation.cpu("lights").use {
                        lights?.prepare(
                            cmd, frame.lights, BindlessTextureRegistry.packSize(frame.blockAtlas.getWidth(0), frame.blockAtlas.getHeight(0)),
                            frame.featureTextureSize, frame.closedFeatureTextures,
                            frame.sky.sunIntensity > 0f, frame.sky.moonIntensity > 0f, skyChanged,
                            frame.featureTextureAnimates,
                        )
                    } ?: st.unusedStorage.handle(),
                )
            val textures = listOf(frame.waterTexture, requireBinding(frame.materialAtlas), requireBinding(frame.materialLookup))

            MemoryStack.stackPush().use { stack ->
                active.descriptors.writeSettings(
                    buildSettings(
                        stack.malloc(PathTraceDescriptorSet.SETTINGS_SIZE),
                        frame,
                        lights != null,
                        depthNeeded && !rrGuides,
                        st.reference.progress,
                        refTarget,
                    ),
                )
            }
            active.descriptors.updateFrameBindings(
                color,
                accel.tlasHandle,
                accel.geometryTableHandle,
                textures,
                extraStorageMap,
                guidesMap,
            )

            val bounceLimit = if (debugView || frame.maxBounces <= 0) 0 else frame.maxBounces
            val spec = pathSpec(lights != null, rrGuides, bounceLimit, refTarget != null)
            val samples = if (spec and MODE_MULTI_SAMPLE != 0) refTarget?.let(st.reference.progress::samplesThisFrame)
                ?: frame.samplesPerPixel else 1
            active.ensureCompiled(spec)
            val desc = active.descriptors
            val barrier: (VkCommandBuffer) -> Unit =
                { it.memoryBarrier(ctx.shaderStages, ctx.shaderStages, RW_ACCESS, RW_ACCESS) }
            val indBarrier: (VkCommandBuffer) -> Unit = {
                it.memoryBarrier(
                    ctx.shaderStages,
                    ctx.shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    RW_ACCESS,
                    RW_ACCESS or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                )
            }

            FrameInstrumentation.gpu(cmd, "path-trace").use {
                if (skyChanged) FrameInstrumentation.gpu(cmd, "sky").use {
                    desc.dispatchGroups(
                        cmd,
                        active.sky,
                        PathTraceLayout.SKY_CACHE_GROUPS_X,
                        PathTraceLayout.SKY_CACHE_GROUPS_Y,
                    )
                    barrier(cmd)
                }
                if (!refComplete) FrameInstrumentation.gpu(cmd, "camera").use {
                    st.recordQueueReset(cmd)
                    desc.dispatch(cmd, active.camera.pipeline, frame.width, frame.height, 0, spec and active.camera.specMask)
                    indBarrier(cmd)
                } else if (refreshRefDepth) {
                    desc.dispatch(cmd, active.camera.pipeline, frame.width, frame.height, 0, MODE_DEPTH_ONLY)
                    barrier(cmd)
                }
                if (lights != null && !refComplete) FrameInstrumentation.gpu(cmd, "lights").use {
                    recordNeeAt(cmd, active, lights, ctx.maxComputeWorkGroupCountX, barrier)
                }
                if (!refComplete && !debugView && lights?.lampsSwitched == true) FrameInstrumentation.gpu(cmd, "grid-lamps").use {
                    resolveWorldGrid(cmd, active, st.worldGrid, WorldGridPhase.CHECK_LAMPS, indBarrier)
                }

                val primarySpec =
                    if (debugView) (spec and (MODE_RR_GUIDES or MODE_MULTI_SAMPLE)) or MODE_DEBUG else spec and active.primary.specMask
                if (refComplete) {
                    desc.dispatch(cmd, active.primary.pipeline, frame.width, frame.height, 0, primarySpec)
                    barrier(cmd)
                } else {
                    for (s in 0..<samples) {
                        if (s > 0) FrameInstrumentation.gpu(cmd, "camera").use {
                            st.recordQueueReset(cmd)
                            desc.dispatch(
                                cmd,
                                active.camera.pipeline,
                                frame.width,
                                frame.height,
                                s,
                                spec and active.camera.specMask,
                            )
                            indBarrier(cmd)
                        }
                        if (debugView) {
                            desc.dispatch(
                                cmd,
                                active.primary.pipeline,
                                frame.width,
                                frame.height,
                                s,
                                primarySpec,
                            )
                            barrier(cmd)
                        } else {
                            FrameInstrumentation.gpu(cmd, "primary").use {
                                desc.dispatch(
                                    cmd,
                                    active.primary.pipeline,
                                    frame.width,
                                    frame.height,
                                    s,
                                    spec and active.primary.specMask,
                                )
                                (if (bounceLimit > 0) indBarrier else barrier)(cmd)
                            }
                            if (bounceLimit > 0) {
                                if (spec and MODE_NEE != 0) FrameInstrumentation.gpu(cmd, "shadow").use {
                                    desc.dispatchIndirect(
                                        cmd,
                                        active.shadow.pipeline,
                                        st.shadowDispatchArgsBuffer(),
                                        st.shadowArgsOffset(),
                                        0,
                                        0,
                                    )
                                    barrier(cmd)
                                }
                                val lastAimed = PathTraceState.lastAimedBounce
                                val wavefrontHops = minOf(bounceLimit, maxOf(LuminaConfig.diffuseMaxBounces, lastAimed))
                                val hasBounceNee = (spec and MODE_BOUNCE_NEE) != 0 && lastAimed > 0
                                val flushBounceNeePerHop = hasBounceNee && (!LuminaConfig.irradianceCache || refTarget != null)
                                for (hop in 1..wavefrontHops) {
                                    val hopSpec = if (hop <= lastAimed) spec else (spec and MODE_BOUNCE_NEE.inv())
                                    val hopHasNee = (hopSpec and MODE_BOUNCE_NEE) != 0
                                    FrameInstrumentation.gpu(cmd, HOP_ZONES[hop - 1]).use {
                                        desc.traceIndirect(cmd, active.rt, hopSpec, st.hopTraceArgsAddress(hop), s or (hop shl 16))
                                        (if (hop < bounceLimit || hasBounceNee) indBarrier else barrier)(cmd)
                                    }
                                    if (flushBounceNeePerHop && hopHasNee) FrameInstrumentation.gpu(cmd, "bounce-nee").use {
                                        desc.dispatchIndirect(
                                            cmd,
                                            active.bounceNee.pipeline,
                                            st.shadowDispatchArgsBuffer(),
                                            st.bounceNeeArgsOffset(),
                                            s,
                                            spec and active.bounceNee.specMask,
                                        )
                                        st.recordBounceNeeReset(cmd)
                                    }
                                }
                                if (bounceLimit > wavefrontHops) {
                                    val tailHop = wavefrontHops + 1
                                    FrameInstrumentation.gpu(cmd, "bounce-tail").use {
                                        desc.traceIndirect(
                                            cmd, active.rtTail, spec and RT_TAIL_SPEC_MASK, st.hopTraceArgsAddress(tailHop), s or (tailHop shl 16),
                                        )
                                        (if (hasBounceNee && !flushBounceNeePerHop) indBarrier else barrier)(cmd)
                                    }
                                }
                                if (hasBounceNee && !flushBounceNeePerHop) FrameInstrumentation.gpu(cmd, "bounce-nee").use {
                                    desc.dispatchIndirect(
                                        cmd,
                                        active.bounceNee.pipeline,
                                        st.shadowDispatchArgsBuffer(),
                                        st.bounceNeeArgsOffset(),
                                        s,
                                        spec and active.bounceNee.specMask,
                                    )
                                    barrier(cmd)
                                }
                            }
                        }
                    }
                    if (!debugView && bounceLimit > 0 && LuminaConfig.debugView == DebugView.OFF) FrameInstrumentation.gpu(cmd, "resolve").use {
                        desc.dispatch(cmd, active.resolve.pipeline, frame.width, frame.height, 0, spec and active.resolve.specMask)
                        barrier(cmd)
                    }
                }
                if (findsSections) accel.recordProxyReadback(cmd)
                if (rrGuides && !refComplete) FrameInstrumentation.gpu(cmd, "specular-motion").use {
                    desc.dispatch(cmd, active.specularMotion, frame.width, frame.height)
                }
                if (!refComplete && !debugView) {
                    FrameInstrumentation.gpu(cmd, "grid-merge").use {
                        resolveWorldGrid(cmd, active, st.worldGrid, WorldGridPhase.BUCKETS, indBarrier, trailingBarrier = false)
                    }
                    FrameInstrumentation.gpu(cmd, "irradiance-cache").use {
                        desc.dispatchGroups(
                            cmd, active.irradianceCacheUpdate, SurfaceCells.BUCKETS / SurfaceCells.GROUP_SIZE, 1, st.irradianceCache.frame,
                        )
                        barrier(cmd)
                    }
                }
            }
            st.bounceSteps?.record(cmd)
            if (radianceRequested && radianceReadback == null) {
                radianceRequested = false
                val sources = buildMap {
                    put("radiance", color)
                    if (rrGuides) {
                        put("normal-roughness", guidesMap.getValue(PathTraceLayout.NORMAL_OUTPUT_BINDING))
                        put("diffuse-albedo", guidesMap.getValue(PathTraceLayout.DIFFUSE_OUTPUT_BINDING))
                        put("specular-albedo", guidesMap.getValue(PathTraceLayout.SPECULAR_OUTPUT_BINDING))
                    }
                }
                radianceReadback = RadianceReadback(ctx).also { it.record(cmd, sources, frame.width, frame.height) }
            }
            val guides = if (rrGuides) publishGuides(cmd, color, guidesMap, rrDisplay, resetHistory) else null
            val outOverlay = if (overlayDepth) depthImg else null
            onPostTrace?.invoke(
                cmd,
                PathTraceOutput(color, frame.width, frame.height, depthImg.takeIf { depthNeeded }, outOverlay, guides),
            )

            val token = ctx.enqueueOnEngineEncoder(cmd)
            accel.markSubmitted(token)
            lights?.submitted(token)
            if (skyChanged) st.lastSky = frame.sky
            renderedDepth = depthImg.takeIf { depthNeeded }
            lastOverlayDepth = outOverlay
            if (refTarget != null) st.reference.progress.submitted(refTarget)
            onSubmitted?.invoke(token)
            radianceReadback?.submitted(token)
            st.bounceSteps?.submitted(token)
            skipReason = null
            true
        }.onFailure { err ->
            state?.invalidate(); renderedDepth = null; lastOverlayDepth = null
            logger.warn("Path tracing failed", err)
        }.getOrDefault(false)
    }

    private fun prepareGuides(
        cmd: VkCommandBuffer,
        frame: PathTraceFrame,
        rrGuides: Boolean,
        depthNeeded: Boolean,
    ): Map<Int, ImageBinding> {
        storageGuidesMap.clear()
        for ((b, img) in guideOutputs) {
            storageGuidesMap[b] = if (rrGuides || b == PathTraceLayout.DEPTH_OUTPUT_BINDING && depthNeeded) img.ensure(
                cmd,
                frame.width,
                frame.height,
            ).let { checkNotNull(img.binding) } else img.bindingOrCreateDummy(cmd)
        }
        return storageGuidesMap
    }

    private fun recordNeeAt(
        cmd: VkCommandBuffer,
        active: Pipelines,
        lights: NeeAtLights,
        maxGroupsX: Long,
        barrier: (VkCommandBuffer) -> Unit,
    ) {
        val surfaces = lights.surfaceUpdateRequired && lights.lightCount > 0
        val bake = surfaces || lights.tableCount > 0
        if (!lights.environmentUpdateRequired && !bake) return
        fun run(phase: NeeAtPhase, groups: Int) {
            if (groups <= 0) return
            val rows = Math.toIntExact((groups + maxGroupsX - 1) / maxGroupsX)
            val cols = (groups + rows - 1) / rows
            active.descriptors.dispatchGroups(cmd, active.neeAtPrepare, cols, rows, phase.ordinal, phase.ordinal)
            barrier(cmd)
        }
        if (lights.environmentUpdateRequired) {
            run(NeeAtPhase.ENVIRONMENT, SKY_OCTANTS)
            run(NeeAtPhase.ENVIRONMENT_TOTAL, 1)
        }
        if (bake) {
            if (lights.tableCount > 0) run(NeeAtPhase.BAKE, lights.tableCount)
            if (surfaces) {
                val groups = neeAtGroups(lights.lightCount)
                if (lights.dirtyLightCount > 0) run(NeeAtPhase.CLASS_FLUX, neeAtGroups(lights.dirtyLightCount))
                if (lights.weightsUpdateRequired) {
                    run(NeeAtPhase.WEIGHT_SUMS, groups)
                    run(NeeAtPhase.GROUP_OFFSETS, 1)
                    run(NeeAtPhase.WEIGHT_OFFSETS, groups)
                }
                if (lights.dirtySectionCount > 0) run(NeeAtPhase.SECTION_WEIGHTS, lights.dirtySectionCount)
            }
        }
    }

    private fun resolveWorldGrid(
        cmd: VkCommandBuffer,
        active: Pipelines,
        grid: SurfaceCells,
        gather: WorldGridPhase,
        barrier: (VkCommandBuffer) -> Unit,
        trailingBarrier: Boolean = true,
    ) {
        val resolve = active.worldGridResolve
        grid.emptyDirtyQueue(cmd)
        active.descriptors.dispatchGroups(cmd, resolve, SurfaceCells.BUCKETS / SurfaceCells.GROUP_SIZE, 1, grid.frame, gather.ordinal)
        barrier(cmd)
        active.descriptors.dispatchIndirect(
            cmd, resolve, grid.handle, SurfaceCells.DIRTY_DISPATCH_OFFSET, grid.frame, WorldGridPhase.MERGE.ordinal,
        )
        if (trailingBarrier) barrier(cmd)
    }

    private fun publishGuides(
        cmd: VkCommandBuffer,
        color: ImageBinding,
        guides: Map<Int, ImageBinding>,
        display: RayReconstructionDisplay,
        reset: Boolean,
    ): RayReconstructionGuides {
        val stages = checkNotNull(context).shaderStages
        cmd.memoryBarrier(
            stages or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            stages or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        fun ImageBinding.dlss() = DlssImageBinding(view, image, format)
        return RayReconstructionGuides(
            noisyColor = color.dlss(),
            diffuseAlbedo = guides.getValue(PathTraceLayout.DIFFUSE_OUTPUT_BINDING).dlss(),
            specularAlbedo = guides.getValue(PathTraceLayout.SPECULAR_OUTPUT_BINDING).dlss(),
            normalRoughness = guides.getValue(PathTraceLayout.NORMAL_OUTPUT_BINDING).dlss(),
            display = display,
            resetHistory = reset,
            depth = guides.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING).dlss(),
            specularMotion = guides.getValue(PathTraceLayout.SPECULAR_MOTION_OUTPUT_BINDING).dlss(),
            biasCurrentColor = guides.getValue(PathTraceLayout.BIAS_CURRENT_COLOR_OUTPUT_BINDING).dlss(),
            ownsDisplayOutput = true,
        )
    }

    private fun buildSettings(
        buf: ByteBuffer,
        frame: PathTraceFrame,
        neeAt: Boolean,
        overlayDepth: Boolean,
        ref: ReferenceProgress,
        refTarget: Int?,
    ): ByteBuffer {
        val prior = if (refTarget != null) ref.priorSamples else -1
        val reliefByte = if (LuminaConfig.reliefMode == ReliefMode.OFF) 0 else {
            val depth = (BlockAtlasIngest.reliefDepth * LuminaConfig.reliefScale).coerceIn(0.0, MAX_RELIEF_DEPTH.toDouble())
            (depth * (255.0 / MAX_RELIEF_DEPTH)).roundToInt().coerceIn(0, 255)
        }
        val matW = frame.materialAtlas.getWidth(0).coerceAtLeast(1)
        val matH = frame.materialAtlas.getHeight(0).coerceAtLeast(1)
        val mat = BlockAtlasIngest.atlasInfo
        val maxMatLod = mat?.maxLod ?: (frame.materialAtlas.mipLevels() - 1).coerceAtLeast(0).toFloat()
        val blockW = frame.blockAtlas.getWidth(0).coerceAtLeast(1).toFloat()
        val blockH = frame.blockAtlas.getHeight(0).coerceAtLeast(1).toFloat()
        val maxBlockLod = minOf((frame.blockAtlas.mipLevels() - 1).coerceAtLeast(0).toFloat(), maxMatLod)
        return Std140Builder.intoBuffer(buf)
            .putVec4(
                frame.accelMaxDistance.coerceAtLeast(0.001f),
                frame.maxBounces.toFloat(),
                LuminaConfig.diffuseMaxBounces.toFloat(),
                frame.transparentIor,
            )
            .putMat4f(frame.viewToWorld).putMat4f(frame.projection)
            .putIVec4(frame.currentSectionX, frame.currentSectionY, frame.currentSectionZ, 0)
            .putVec4(frame.cameraOffset.x, frame.cameraOffset.y, frame.cameraOffset.z, frame.blockLightIntensity)
            .putIVec4(
                (if (LuminaConfig.subsurface != SubsurfaceMode.OFF) 4 else 0) or (if (frame.upscaling) 8 else 0) or (reliefByte shl 8) or ((frame.rainWetness.coerceIn(
                    0f,
                    1f,
                ) * 255f).roundToInt() shl 16),
                if (prior >= 0) prior else frame.frameIndex,
                (if (frame.russianRoulette) 8 else 0) or (if (frame.cameraInWater) 16 else 0) or (if (overlayDepth) 32 else 0) or (if (LuminaConfig.irradianceCache && refTarget == null) 64 else 0) or (if (LuminaConfig.waterNormal == WaterNormalMode.NOISE) frame.waveTileLog2 shl 16 else 0) or (LuminaConfig.debugView.ordinal shl 8),
                prior,
            )
            .putVec4(frame.viewEyeOffset.x, frame.viewEyeOffset.y, frame.viewEyeOffset.z, frame.mipBias)
            .putVec4(
                frame.sky.sunDirection.x,
                frame.sky.sunDirection.y,
                frame.sky.sunDirection.z,
                (refTarget?.let(ref::samplesThisFrame) ?: frame.samplesPerPixel).toFloat(),
            )
            .putVec4(
                frame.sky.sunIntensity,
                frame.sky.moonIntensity,
                frame.sky.sunAngularRadius,
                frame.waveTicks / SharedConstants.TICKS_PER_SECOND,
            )
            .putMat4f(frame.specularReprojection ?: identityMatrix)
            .putIVec4(if (neeAt) 1 else 0, LuminaConfig.cellTrainingInterval - 1, PathTraceState.lastAimedBounce, 0)
            .putMat4f(inverseProjection.set(frame.projection).invert())
            .putVec4(
                LuminaConfig.cacheTolerance.toFloat(),
                mat?.invAtlasWidth ?: (1f / matW),
                mat?.invAtlasHeight ?: (1f / matH),
                maxMatLod,
            )
            .putIVec4(mat?.gridWidth ?: matW, mat?.gridHeight ?: matH, mat?.gridShift ?: UNPACKED_GRID_SHIFT, 0)
            .putVec4(blockW, blockH, maxBlockLod, LuminaConfig.globalDiscoveryFloor.toFloat())
            .get()
    }

    private fun pathSpec(nee: Boolean, rrGuides: Boolean, bounceLimit: Int, isRef: Boolean): Int {
        var s = 0
        if (nee) s = s or MODE_NEE
        if (rrGuides) s = s or MODE_RR_GUIDES
        if (LuminaConfig.reflectionGuides == ReflectionGuideMode.ALWAYS) s = s or MODE_REFLECTION_ALWAYS
        if (bounceLimit <= 0) s = s or MODE_NO_BOUNCES
        if (nee && bounceLimit > 0 && PathTraceState.lastAimedBounce > 0) s = s or MODE_BOUNCE_NEE
        if (isRef || LuminaConfig.samplesPerPixel > 1) s = s or MODE_MULTI_SAMPLE
        if (LuminaConfig.reliefMode != ReliefMode.OFF) s = s or MODE_RELIEF
        return s
    }

    private fun inputBarrier(cmd: VkCommandBuffer, dst: Int) {
        val src =
            VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT or VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT or VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or dst
        cmd.memoryBarrier(
            src,
            dst,
            VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT or VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT or VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR,
        )
    }

    private fun requireBinding(view: GpuTextureView): ImageBinding =
        imageBindingOf(view) ?: error("Vulkan image binding required")

    private fun skip(reason: String): Boolean {
        if (reason != skipReason) logger.info("Skipping path trace: {}", reason); skipReason = reason; return false
    }

    override fun close() {
        precompile?.join(); precompile = null
        releaseWorldResources()
        pipelines?.close(); pipelines = null
        context = null
    }

    private companion object {
        val logger = LoggerFactory.getLogger("lumina-gi")
        const val OUTPUT_USAGE =
            VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
        const val RW_ACCESS = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT
        val HOP_ZONES = List(PathTraceState.MAX_BOUNCE_HOPS) { "bounce-${it + 1}" }
        const val MODE_NEE = 1 shl 0
        const val MODE_RR_GUIDES = 1 shl 1
        const val MODE_REFLECTION_ALWAYS = 1 shl 2
        const val MODE_NO_BOUNCES = 1 shl 9
        const val MODE_BOUNCE_NEE = 1 shl 10
        const val MODE_MULTI_SAMPLE = 1 shl 12
        const val MODE_RELIEF = 1 shl 14
        const val MODE_DEBUG = 1 shl 16
        const val MODE_DEPTH_ONLY = 1 shl 17
        const val RT_SPEC_MASK = MODE_NEE or MODE_BOUNCE_NEE or MODE_MULTI_SAMPLE
        const val RT_TAIL_SPEC_MASK = MODE_NEE or MODE_MULTI_SAMPLE

        fun selectBounceShader(ser: Boolean): String = when {
            BounceStepTiming.enabled && ser -> "assets/lumina/shaders/path_bounce_profile_ser_rgen.spv"
            BounceStepTiming.enabled -> "assets/lumina/shaders/path_bounce_profile_rgen.spv"
            ser -> "assets/lumina/shaders/path_bounce_ser_rgen.spv"
            else -> "assets/lumina/shaders/path_bounce_rgen.spv"
        }
    }
}

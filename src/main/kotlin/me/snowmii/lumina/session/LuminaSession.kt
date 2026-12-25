package me.snowmii.lumina.session

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.dlss.api.RayReconstructionDisplay
import me.snowmii.dlss.api.RayReconstructionGuides
import me.snowmii.lumina.debug.Capture
import me.snowmii.lumina.debug.DebugOverlays
import me.snowmii.lumina.debug.MemoryLog
import me.snowmii.lumina.display.DisplayFrameSource
import me.snowmii.lumina.display.DisplayOutputPass
import me.snowmii.lumina.display.ExposureMeter
import me.snowmii.lumina.display.ExposureState
import me.snowmii.lumina.display.HdrDisplay
import me.snowmii.lumina.display.OverlayDepth
import me.snowmii.lumina.display.PostProcessPass
import me.snowmii.lumina.gi.BounceStepTiming
import me.snowmii.lumina.gi.PathTraceFrame
import me.snowmii.lumina.gi.PathTraceLayout
import me.snowmii.lumina.gi.PathTracer
import me.snowmii.lumina.gi.RadianceReadback
import me.snowmii.lumina.gi.SceneLightSink
import me.snowmii.lumina.gi.SkyLighting
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissiveSprites
import me.snowmii.lumina.scene.SceneAccel
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.terrain.RayOnlySectionCompiler
import me.snowmii.lumina.setting.ConfigPanel
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.PanelRow
import me.snowmii.lumina.setting.WaterNormalMode
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.clearColorImage
import me.snowmii.lumina.vk.commands.imageBindingOf
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.pipeline.createSampler
import me.snowmii.lumina.water.WaterWaves
import me.snowmii.lumina.water.WaveSpectrum
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.block.BlockStateModelSet
import net.minecraft.client.renderer.block.FluidStateModelSet
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.state.level.LevelRenderState
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.material.FogType
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector3f
import org.lwjgl.vulkan.VK10

class LuminaSession : DisplayFrameSource, AutoCloseable {
    private val dlssLoaded = FabricLoader.getInstance().isModLoaded("mc-dlss")
    private val lights = SceneLightSink()
    private val pathTracer = PathTracer()
    private val exposureState = ExposureState()
    private val rainWetness = RainWetness()
    private var referenceSky: SkylightFrame? = null

    private var context: VulkanContext? = null
    private var textures: BindlessTextureRegistry? = null
    private var sceneAccel: SceneAccel? = null
    private var waterWaves: WaterWaves? = null
    private var dummyWater: GpuImage? = null
    private var dummyWaterSampler = VK10.VK_NULL_HANDLE
    private var postProcess: PostProcessPass? = null
    private var exposureMeter: ExposureMeter? = null
    override var displayOutput: DisplayOutputPass? = null; private set

    private var lastLevel: ClientLevel? = null
    private var overlayDepthRequested = false
    private var tracedThisFrame = false
    private var worldLinearValid = false
    private var historyResetPending = false
    private var visualRevision = 0L
    private var frameCounter = 0
    private var lastTickNanos = 0L
    private var pendingSdrTarget: ImageBinding? = null
    private var lastGuides: RayReconstructionGuides? = null
    private var latchedBlockAtlas: GpuTextureView? = null
    private var latchedMatAtlas: GpuTextureView? = null
    private var latchedMatLookup: GpuTextureView? = null
    private var projectionCaptured = false
    private var overlayDepthJitterX = 0f
    private var overlayDepthJitterY = 0f
    private val levelProjection = Matrix4f()
    private val scratchBaseProjection = Matrix4f()
    private val scratchViewToWorld = Matrix4f()
    private val scratchViewEyeOffset = Vector3f()
    private val scratchInvMat = Matrix4f()
    private var sectionCompiler: RayOnlySectionCompiler? = null

    fun install() {
        DisplayOutputPass.frameSource = this
        bindConfig()
        FrameInstrumentation.install()
        MemoryLog.install()
        MemoryLog.extraInfo = { textures?.let { "tex=${it.usedCount}/${it.capacity}" }.orEmpty() }
        DebugOverlays.install()
        Capture.install()
        VulkanContext.onRegistered(::onVulkanReady)
        ClientTickEvents.END_CLIENT_TICK.register(::onClientTick)
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ -> onLevelChange(null) }
        if (dlssLoaded) DlssBridge.install({ lastGuides.takeIf { skipsWorldRaster() } }, { displayOutput }, ::worldLinearView)
    }

    private fun bindConfig() {
        LuminaConfig.loadConfig()
        LuminaConfig.hdrSupported = { HdrDisplay.supported }
        LuminaConfig.hdrActive = { HdrDisplay.active }
        syncHdrConfig()
        Emission.emitterAreaScaling = LuminaConfig.emitterAreaScaling
        LuminaConfig.addChangeListener { change ->
            when (change) {
                LuminaConfig.Change.ENABLED -> {
                    visualRevision++
                    if (!LuminaConfig.enabled) {
                        forgetTracedFrame()
                        restartVanillaWorld()
                    }
                    requestHistoryReset()
                    if (dlssLoaded) {
                        DlssBridge.updateReferenceMode(); DlssBridge.syncFrameGeneration()
                    }
                }

                LuminaConfig.Change.REFERENCE_MODE, LuminaConfig.Change.REFERENCE_SAMPLES -> {
                    visualRevision++; requestHistoryReset()
                    if (dlssLoaded) DlssBridge.updateReferenceMode()
                }

                LuminaConfig.Change.HISTORY_RESET -> requestHistoryReset()
                LuminaConfig.Change.HDR_ENABLED -> {
                    syncHdrConfig(); HdrDisplay.onSettingChanged()
                }

                LuminaConfig.Change.HDR_CALIBRATION -> syncHdrConfig()
                LuminaConfig.Change.EMITTER_AREA_SCALING -> {
                    Emission.emitterAreaScaling = LuminaConfig.emitterAreaScaling; visualRevision++; requestHistoryReset()
                }

                LuminaConfig.Change.RELIEF_MODE -> {
                    visualRevision++; requestHistoryReset()
                }

                LuminaConfig.Change.LOADED -> {
                    syncHdrConfig(); Emission.emitterAreaScaling =
                        LuminaConfig.emitterAreaScaling; visualRevision++; requestHistoryReset()
                    if (dlssLoaded) {
                        DlssBridge.updateReferenceMode(); DlssBridge.syncFrameGeneration()
                    }
                }
            }
        }
        ConfigPanel.install(
            ::dlssRows,
            { if (dlssLoaded) DlssBridge.syncFrameGeneration() },
            DebugOverlays,
        )
    }

    /** Vanilla builds no part of the world while Lumina draws it. */
    private fun restartVanillaWorld() = Minecraft.getInstance().levelExtractor.allChanged()

    private fun syncHdrConfig() = HdrDisplay.configure(
        LuminaConfig.hdrEnabled, LuminaConfig.hdrManualCalibration,
        LuminaConfig.hdrPaperWhiteNits.toFloat(), LuminaConfig.hdrPeakNits.toFloat(),
    )

    fun onVulkanReady(ctx: VulkanContext) {
        closeDisplayGpu()
        context = ctx
        val tex = BindlessTextureRegistry(
            ctx,
            PathTraceLayout.PRESENT_BINDINGS.size,
            MAX_BINDLESS_TEXTURES,
            TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
        )
        textures = tex
        sceneAccel = SceneAccel(ctx, lights, tex)
        pathTracer.initialize(ctx, tex.layout) { tex.set }
        postProcess = PostProcessPass(ctx)
        exposureMeter = ExposureMeter(ctx)
        displayOutput = DisplayOutputPass(ctx)
        dummyWaterSampler = ctx.createSampler(VK10.VK_FILTER_NEAREST)
        val dummy = GpuImage.create2D(
            ctx.vkDevice,
            1,
            1,
            VK10.VK_FORMAT_R16G16_SFLOAT,
            VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            arrayView = true,
        )
        val cmd = ctx.allocateRecordingCommandBuffer()
        cmd.transitionToGeneral(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, dummy.image)
        cmd.clearColorImage(dummy.image, 0f)
        ctx.enqueueOnEngineEncoder(cmd)
        dummyWater = dummy
    }

    fun onLevelChange(level: ClientLevel?) {
        if (level === lastLevel) return
        lastLevel = level; referenceSky = null
        rainWetness.reset(); exposureState.reset(); sceneAccel?.reset()
        lights.clearTerrain(); lights.clearFeatures()
        pathTracer.invalidateWorld()
        if (level == null) {
            postProcess?.retireSdrTarget(); pathTracer.releaseWorldResources()
        }
        forgetTracedFrame()
        overlayDepthRequested = false; historyResetPending = true
        overlayDepthJitterX = 0f; overlayDepthJitterY = 0f; scratchViewEyeOffset.zero()
    }

    fun beginResourceReload() {
        textures?.clear(); sceneAccel?.reset(); pathTracer.invalidateWorld()
        latchedBlockAtlas = null; latchedMatAtlas = null; latchedMatLookup = null
        forgetTracedFrame()
    }

    fun onResourceReload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        BlockAtlasIngest.reload(resources, blocks); visualRevision++; requestHistoryReset()
    }

    fun onModelsLoaded(blocks: BlockStateModelSet, fluids: FluidStateModelSet) {
        EmissiveSprites.rebuild(blocks, fluids)
        sectionCompiler = null
        requestHistoryReset()
    }

    fun closeResourceAtlases() {
        BlockAtlasIngest.close()
        sectionCompiler = null; projectionCaptured = false
        latchedBlockAtlas = null; latchedMatAtlas = null; latchedMatLookup = null
        forgetTracedFrame()
    }

    override fun worldLinearView(): Long =
        if (worldLinearValid) postProcess?.worldLinear?.view ?: VK10.VK_NULL_HANDLE else VK10.VK_NULL_HANDLE

    private fun forgetTracedFrame() {
        tracedThisFrame = false; worldLinearValid = false; lastGuides = null
    }

    fun skipsWorldRaster(): Boolean = LuminaConfig.enabled && tracedThisFrame
    fun worldOverlayProjection(): GpuBufferSlice? = if (dlssLoaded) DlssBridge.worldOverlayProjection() else null
    fun renderNativeSeeThrough(target: RenderTarget, frame: FeatureRenderDispatcher.PreparedFrame): Boolean =
        dlssLoaded && DlssBridge.renderNativeSeeThrough(target, frame)

    fun requestHistoryReset() {
        historyResetPending = true; if (dlssLoaded) DlssBridge.requestHistoryReset()
    }

    fun requestOverlayDepth() {
        overlayDepthRequested = true
    }

    fun noteTextureViewClosed() {
        textures?.noteViewClosed()
    }

    fun captureProjection(projection: Matrix4f) {
        if (!projectionCaptured) {
            levelProjection.set(projection); projectionCaptured = true
        }
    }

    fun loadColumn(level: ClientLevel, chunk: ChunkPos) {
        sceneAccel?.onChunkLoaded(level, chunk)
    }

    fun isSectionTraceable(pos: BlockPos): Boolean = sceneAccel?.sections?.isMeshed(SectionPos.asLong(pos)) == true
    fun onChunkUnload(chunk: LevelChunk) {
        sceneAccel?.onChunkUnload(chunk)
    }

    fun markDirty(pos: BlockPos) {
        sceneAccel?.markDirty(pos)
    }

    fun blockEntityUpdated(pos: BlockPos) {
        sceneAccel?.blockEntityUpdated(pos)
    }

    fun blockEventReceived(pos: BlockPos) {
        sceneAccel?.blockEventReceived(pos)
    }

    fun entityMutated(entityId: Int) {
        sceneAccel?.entityMutated(entityId)
    }

    fun dropUnloadedColumns(level: ClientLevel) {
        sceneAccel?.dropUnloadedColumns(level)
    }

    fun renderWorldIfNeeded(): Boolean {
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return false
        val target = mc.gameRenderer.mainRenderTarget()
        val camera = mc.gameRenderer.mainCamera()
        val levelState = mc.gameRenderer.gameRenderState().levelRenderState
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val compiler = sectionCompiler ?: RayOnlySectionCompiler(mc) { action ->
            LuminaRenderState.buildForRays { action() }
        }.also { sectionCompiler = it }
        camera.getViewRotationMatrix(scratchViewToWorld).invert()
        scratchBaseProjection.set(levelState.cameraRenderState.projectionMatrix)
        if (!projectionCaptured) levelProjection.set(scratchBaseProjection)
        effectiveEyeInView(scratchBaseProjection, levelProjection, scratchViewEyeOffset, scratchInvMat)
        if (projectionCaptured && scratchBaseProjection.m23() != 0f) {
            val wScale = -scratchBaseProjection.m23()
            overlayDepthJitterX = 0.5f * (scratchBaseProjection.m20() - levelProjection.m20()) / wScale
            overlayDepthJitterY = 0.5f * (scratchBaseProjection.m21() - levelProjection.m21()) / wScale
        } else {
            overlayDepthJitterX = 0f
            overlayDepthJitterY = 0f
        }
        projectionCaptured = false
        return FrameInstrumentation.cpu("lumina").use {
            FrameInstrumentation.gpu("lumina").use {
                renderWorldFrame(
                    level, camera.position(), levelState.worldPartialTicks, scratchViewToWorld, levelProjection,
                    target.width, target.height, blockAtlas, compiler, levelState, target,
                )
            }
        }
    }

    fun requestRadiance() = pathTracer.requestRadiance()
    fun pollRadiance(): List<RadianceReadback.Image>? = pathTracer.pollRadiance()
    fun bounceStepTotals(): BounceStepTiming.Totals? = pathTracer.bounceStepTotals()
    fun referenceSamples(): Int = pathTracer.referenceSamples()
    fun dlssRows(): List<PanelRow> = if (dlssLoaded) DlssBridge.panelRows() else emptyList()

    fun clearMainIfWorldLinear(target: RenderTarget) {
        if (!worldLinearValid) return
        val ctx = context ?: return
        val img = imageBindingOf(target.colorTextureView) ?: return
        val cmd = ctx.allocateRecordingCommandBuffer()
        cmd.clearColorImage(img.image, 0f, 0f, 0f, 0f)
        ctx.enqueueOnEngineEncoder(cmd)
    }

    fun copyOverlayDepth(target: RenderTarget): Boolean {
        val ctx = context ?: return false
        val depth = pathTracer.activeOverlayDepth ?: return false
        return target.depthTextureView?.let {
            OverlayDepth.copyTracedDepth(
                ctx,
                depth,
                it,
                overlayDepthJitterX,
                overlayDepthJitterY,
            )
        } == true
    }

    private fun latchFrameState(blockAtlas: GpuTextureView): Boolean {
        if (!BlockAtlasIngest.isUploaded) return false
        latchedBlockAtlas = blockAtlas
        latchedMatAtlas = BlockAtlasIngest.textureView
        latchedMatLookup = BlockAtlasIngest.lookupView
        return latchedMatAtlas != null && latchedMatLookup != null
    }

    fun renderWorldFrame(
        level: ClientLevel, cameraPos: Vec3, partialTick: Float, viewToWorld: Matrix4f, projection: Matrix4f,
        width: Int, height: Int, blockAtlas: GpuTextureView, compiler: SectionCompiler,
        drawn: LevelRenderState? = null, sdrTarget: RenderTarget? = null,
    ): Boolean {
        forgetTracedFrame()
        if (!LuminaConfig.enabled) return false
        onLevelChange(level)
        val ctx = context ?: return false
        val tex = textures ?: return false
        val accel = sceneAccel ?: return false
        val post = postProcess ?: return false
        val meter = exposureMeter ?: return false
        if (!latchFrameState(blockAtlas)) return false

        val closed = tex.retireClosedViews(); val loaded = tex.pollPendingUploads(); tex.setBlockAtlas(blockAtlas)
        val water = ensureWater(ctx)
        val waveTicks = Math.floorMod(level.gameTime, SharedConstants.TICKS_PER_GAME_DAY.toLong()) + partialTick
        if (LuminaConfig.waterNormal == WaterNormalMode.NOISE) {
            val cmd = ctx.allocateRecordingCommandBuffer()
            FrameInstrumentation.gpu(cmd, "water-waves").use { waterWaves?.record(cmd, waveTicks) }
            ctx.enqueueOnEngineEncoder(cmd)
        }
        val renderDist = Minecraft.getInstance().options.effectiveRenderDistance
        var updated: SceneAccel.Bindings? = null
        FrameInstrumentation.cpu("accel").use {
            if (accel.prepareFrame(level, cameraPos, compiler, renderDist, LuminaConfig.reliefMode, drawn, closed + loaded)) {
                val frameToken = FrameInstrumentation.cpu("accel-sync").use {
                    ctx.submitAheadOfFrame { cmd ->
                        FrameInstrumentation.gpu(cmd, "accel-async").use {
                            updated = accel.recordFrameSync(cmd)
                        }
                    }
                }
                accel.sealFrame(frameToken)
            } else {
                updated = accel.bindings()
            }
            accel.submitBackgroundStatic(level)
        }
        if (updated == null) return false

        val now = System.nanoTime()
        val dt = if (lastTickNanos > 0L) ((now - lastTickNanos) * 1e-9).toFloat().coerceIn(0f, 0.25f) else 0.016f
        lastTickNanos = now
        meter.poll(exposureState)
        val exposure = exposureState.update(dt, LuminaConfig.autoExposure, LuminaConfig.exposureCompensation.toFloat())
        if (dlssLoaded) DlssBridge.updateExposure(exposure)

        val attributes = Minecraft.getInstance().gameRenderer.mainCamera().attributeProbe()
        val sunAngle = Math.toRadians(attributes.getValue(EnvironmentAttributes.SUN_ANGLE, partialTick).toDouble()).toFloat()
        val skyFrame = referenceSky.takeIf { LuminaConfig.referenceMode } ?: when {
            !level.dimensionType().hasSkyLight() -> Skylight.NO_SKYLIGHT
            else -> Skylight.at(sunAngle, attributes.getValue(EnvironmentAttributes.MOON_PHASE, partialTick))
        }
        referenceSky = skyFrame
        val rain = rainWetness.update(
            level.getRainLevel(partialTick),
            level.gameTime,
            LuminaConfig.rainSoakMinutes * 60f,
            LuminaConfig.rainDryMinutes * 60f,
        )
        val inWater = Minecraft.getInstance().gameRenderer.mainCamera().fluidInCamera == FogType.WATER
        val specReproj = if (dlssLoaded) DlssBridge.specularReprojection() else null
        val rrActive = dlssLoaded && specReproj != null && !LuminaConfig.referenceMode
        val srActive = dlssLoaded && !rrActive && !LuminaConfig.referenceMode && sdrTarget != null
        pendingSdrTarget = if (srActive) imageBindingOf(sdrTarget.colorTextureView) else null

        val sx = accel.anchorX shr 4
        val sy = accel.anchorY shr 4
        val sz = accel.anchorZ shr 4
        val frame = PathTraceFrame(
            latchedMatAtlas!!,
            latchedMatLookup!!,
            latchedBlockAtlas!!,
            water,
            WaveSpectrum.tileLog2,
            width,
            height,
            viewToWorld,
            projection,
            sx,
            sy,
            sz,
            Vector3f((cameraPos.x - accel.anchorX).toFloat(), (cameraPos.y - accel.anchorY).toFloat(), (cameraPos.z - accel.anchorZ).toFloat()),
            scratchViewEyeOffset,
            SkyLighting(skyFrame.sunDirection, skyFrame.sunIntensity, skyFrame.moonIntensity, Skylight.SUN_ANGULAR_RADIUS),
            frameCounter++,
            LuminaConfig.maxBounces,
            LuminaConfig.blockLightIntensityMultiplier.toFloat(),
            renderDist * 16f,
            LuminaConfig.transparentIor.toFloat(),
            LuminaConfig.samplesPerPixel,
            LuminaConfig.russianRoulette,
            specReproj,
            accel.sections,
            lights,
            tex::packedSize,
            tex::animatesPixels,
            closed,
            inWater,
            if (LuminaConfig.mipBias) -0.5f else 0f,
            rain,
            waveTicks,
            visualRevision,
            rrActive || srActive,
        )
        val reset = historyResetPending.also { historyResetPending = false }
        val rrDisplay = if (rrActive) RayReconstructionDisplay { c, rad, _, w, h ->
            FrameInstrumentation.gpu(c, "post").use {
                post.recordToLinear(
                    c,
                    ImageBinding(rad.view, rad.image, rad.format),
                    w,
                    h,
                    exposure,
                    LuminaConfig.tonemapOperator.ordinal,
                    LuminaConfig.bloom.toFloat(),
                    HdrDisplay.headroomRatio(),
                )
            }
            worldLinearValid = true
        } else null
        val ok = FrameInstrumentation.cpu("path-trace").use {
            pathTracer.render(
                accel, frame, overlayDepth = overlayDepthRequested,
                rrDisplay = rrDisplay, resetHistory = reset,
                onPostTrace = { c, out ->
                    FrameInstrumentation.gpu(c, "exposure").use { meter.record(c, out.color, exposureState.generation) }
                    lastGuides = out.guides?.copy(ownsDisplayOutput = true)
                    if (!rrActive) FrameInstrumentation.gpu(c, "post").use {
                        if (srActive && pendingSdrTarget != null) {
                            post.recordToSdr(
                                c,
                                out.color,
                                pendingSdrTarget!!,
                                out.width,
                                out.height,
                                exposure,
                                LuminaConfig.tonemapOperator.ordinal,
                                LuminaConfig.bloom.toFloat(),
                            )
                            worldLinearValid = false
                        } else {
                            post.recordToLinear(
                                c,
                                out.color,
                                out.width,
                                out.height,
                                exposure,
                                LuminaConfig.tonemapOperator.ordinal,
                                LuminaConfig.bloom.toFloat(),
                                HdrDisplay.headroomRatio(),
                            )
                            worldLinearValid = true
                        }
                    }
                },
                onSubmitted = { token -> meter.submitted(token) },
            )
        }
        pendingSdrTarget = null
        tracedThisFrame = ok
        if (!ok) {
            worldLinearValid = false; lastGuides = null
        }
        overlayDepthRequested = false
        return ok
    }

    private fun ensureWater(ctx: VulkanContext): ImageBinding {
        if (LuminaConfig.waterNormal == WaterNormalMode.NOISE) return (waterWaves ?: WaterWaves(ctx).also {
            waterWaves = it
        }).texture
        waterWaves?.let { old -> waterWaves = null; ctx.retire(ctx.lastSubmittedToken(), old::close) }
        val d = checkNotNull(dummyWater)
        return ImageBinding(d.view, d.image, VK10.VK_FORMAT_R16G16_SFLOAT, dummyWaterSampler)
    }

    private fun onClientTick(mc: Minecraft) {
        onLevelChange(mc.level)
        MemoryLog.tick()
    }

    fun closeDisplayGpu() {
        val ctx = context
        ctx?.waitForDeviceIdle()
        ctx?.completeAfterDeviceIdle()
        displayOutput?.close(); displayOutput = null
        exposureMeter?.close(); exposureMeter = null
        postProcess?.close(); postProcess = null
        waterWaves?.close(); waterWaves = null
        dummyWater?.close(); dummyWater = null
        if (ctx != null && dummyWaterSampler != VK10.VK_NULL_HANDLE) VK10.vkDestroySampler(
            ctx.vkDevice,
            dummyWaterSampler,
            null,
        )
        dummyWaterSampler = VK10.VK_NULL_HANDLE
        pathTracer.releaseWorldResources(); sceneAccel?.close(); sceneAccel = null; textures?.close(); textures = null
        forgetTracedFrame()
    }

    override fun close() {
        closeDisplayGpu(); pathTracer.close(); FrameInstrumentation.close(); context?.closeAsyncCompute(); context = null
    }

    private companion object {
        const val MAX_BINDLESS_TEXTURES = 4096
    }
}

package me.snowmii.lumina

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.frontend.FrontendCommandEncoder
import me.snowmii.dlss.api.RayReconstructionDisplay
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.debug.ReferenceScenario
import me.snowmii.lumina.display.ExposureMeter
import me.snowmii.lumina.display.ExposureState
import me.snowmii.lumina.display.HdrDisplay
import me.snowmii.lumina.display.OverlayDepth
import me.snowmii.lumina.display.PostProcessPass
import me.snowmii.lumina.display.DisplayFrameSource
import me.snowmii.lumina.display.DisplayOutputPass
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.accel.features.FeatureCapture
import me.snowmii.lumina.engine.accel.features.FeatureScene
import me.snowmii.lumina.engine.accel.features.FeatureShapes
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.gi.PathTraceFrame
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.engine.requireBinding
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.RainWetness
import me.snowmii.lumina.frame.Skylight
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.commands.copyImage
import me.snowmii.lumina.vk.commands.imageBarriers
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.level.material.FogType
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log2

internal fun effectiveEyeInView(
    baseProjection: Matrix4f,
    renderedProjection: Matrix4f,
    target: Vector3f = Vector3f(),
    scratch: Matrix4f = Matrix4f(),
): Vector3f = scratch.set(baseProjection).invert().mul(renderedProjection).invert().transformPosition(target.set(0f, 0f, 0f))

class LuminaRenderer : DisplayFrameSource {
    private val featureCapture = FeatureCapture()
    private val terrain = TerrainSections()
    private val features = FeatureScene(terrain.lightArena.ids)
    private val mc get() = Minecraft.getInstance()
    private var frameIndex = 0
    var tracedLastFrame = false
    @Volatile
    var hasWorldLinear = false
        private set
    @Volatile
    override var displayOutput: DisplayOutputPass? = null
        private set
    private val exposureState = ExposureState()
    private var exposureMeter: ExposureMeter? = null
    private var postProcessPass: PostProcessPass? = null
    private var sdrOutput: ResizableImage? = null
    private val levelProjectionMatrix = Matrix4f()
    private val rainWetness = RainWetness()
    private var projectionCaptured = false
    private var overlayDepthRequested = false
    private var overlayDepthReady = false
    private var overlayDepthJitterX = 0f
    private var overlayDepthJitterY = 0f

    private val pendingHistoryReset = AtomicBoolean(false)
    private var referenceSnapshot: ReferenceSnapshot? = null

    private val rrDisplay = RayReconstructionDisplay { command, source, _, width, height ->
        val pass = postProcessPass ?: return@RayReconstructionDisplay
        pass.recordToLinear(
            command,
            ImageBinding(source.view(), source.image(), source.format()),
            width,
            height,
            exposureState.currentExposure,
            HdrDisplay.headroomRatio(),
            LuminaConfig.tonemapOperator.ordinal,
            LuminaConfig.bloom.toFloat(),
        )
        hasWorldLinear = true
    }

    fun install() {
        VulkanContext.onRegistered { registered ->
            closeGpu()
            displayOutput = DisplayOutputPass(registered)
            DisplayOutputPass.frameSource = this
            if (!registered.rayTracingPipelineEnabled) return@onRegistered
            exposureMeter = ExposureMeter(registered)
            postProcessPass = PostProcessPass(registered)
            sdrOutput = ResizableImage(
                registered,
                defaultFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM,
                usage = VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            )
            exposureState.reset()
        }
    }

    override fun worldLinearView(): Long = if (hasWorldLinear) postProcessPass?.worldLinear?.view ?: 0L else 0L

    fun clearMainIfWorldLinear(target: RenderTarget) {
        if (!hasWorldLinear) return
        val color = target.colorTexture ?: return
        clearColor(color)
    }

    fun closeGpu() {
        hasWorldLinear = false
        if (DisplayOutputPass.frameSource === this) DisplayOutputPass.frameSource = null
        displayOutput?.close()
        displayOutput = null
        sdrOutput?.close()
        sdrOutput = null
        postProcessPass?.close()
        postProcessPass = null
        exposureMeter?.close()
        exposureMeter = null
    }

    fun isReferenceFrozen(): Boolean = referenceSnapshot?.settled == true

    private val scratchViewToWorld = Matrix4f()
    private val scratchBaseProjection = Matrix4f()
    private val scratchHwCameraOffset = Vector3f()
    private val scratchViewEyeOffset = Vector3f()
    private val scratchInvMat = Matrix4f()

    fun beginWorldFrame() {
        frameIndex++
        hasWorldLinear = false
        projectionCaptured = false
        overlayDepthRequested = false
        overlayDepthReady = false
        HardwarePathTracer.discardGuides()
    }

    fun requestOverlayDepth() {
        overlayDepthRequested = true
    }

    fun copyOverlayDepth(target: RenderTarget): Boolean {
        if (!overlayDepthReady) return false
        val context = VulkanContext.getCurrent() ?: return false
        val source = HardwarePathTracer.lastOverlayDepth ?: return false
        val depth = target.depthTextureView ?: return false
        return LuminaFrameProfiler.gpu(LuminaFrameProfiler.Zone.GPU_OVERLAY_DEPTH).use {
            OverlayDepth.copyTracedDepth(context, source, depth, overlayDepthJitterX, overlayDepthJitterY)
        }
    }

    fun captureProjection(projectionMatrix: Matrix4f) {
        if (projectionCaptured) return
        levelProjectionMatrix.set(projectionMatrix)
        projectionCaptured = true
    }

    fun render() {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.LUMINA).use {
            LuminaFrameProfiler.gpu(LuminaFrameProfiler.Zone.GPU_LUMINA).use {
                try {
                    renderProfiled()
                } finally {
                    featureCapture.endFrame()
                }
            }
        }
    }

    private fun renderProfiled() {
        val target = mc.gameRenderer.mainRenderTarget()
        val color = target.colorTextureView ?: return
        val replaceRaster = Lumina.skipsWorldRaster()
        val outputWidth = if (Lumina.dlssLoaded) DLSSIntegration.upscalingOutputWidth() else null
        val upscaling = outputWidth != null
        val directRrOutput = upscaling && replaceRaster && DLSSIntegration.rayReconstructionActive()
        if (Lumina.dlssLoaded) DLSSIntegration.syncFrameGeneration()
        val sceneDepth = target.depthTextureView.takeIf { upscaling && replaceRaster && !directRrOutput }
        val renderWidth = color.getWidth(0)
        val renderHeight = color.getHeight(0)
        val levelState = mc.gameRenderer.gameRenderState().levelRenderState
        val hasSkyLight = mc.level?.dimensionType()?.hasSkyLight() ?: true
        val attributes = mc.gameRenderer.mainCamera().attributeProbe()
        val liveSunAngleRadians =
            attributes.getValue(EnvironmentAttributes.SUN_ANGLE, levelState.worldPartialTicks) * (Math.PI / 180.0).toFloat()
        val liveMoonPhase = attributes.getValue(EnvironmentAttributes.MOON_PHASE, levelState.worldPartialTicks)
        val rainLevel = if (LuminaConfig.wetSurfaces) mc.level?.getRainLevel(1f) ?: 0f else 0f
        val liveWetness = rainWetness.update(
            rainLevel, mc.level?.levelData?.gameTime ?: 0L,
            LuminaConfig.rainSoakMinutes * 60f, LuminaConfig.rainDryMinutes * 60f,
        )
        val liveWaveTicks = mc.level?.let {
            (it.levelData.gameTime % SharedConstants.TICKS_PER_GAME_DAY) + levelState.worldPartialTicks
        } ?: 0f
        val snapshot = syncReferenceSnapshot(liveSunAngleRadians, liveWetness, liveWaveTicks)
        val frozen = snapshot?.settled == true
        val sunAngle = snapshot?.sunAngleRadians ?: liveSunAngleRadians
        val skylight = if (hasSkyLight) Skylight.at(sunAngle, liveMoonPhase) else Skylight.NO_SKYLIGHT
        exposureMeter?.poll(exposureState)
        val currentExposure = exposureState.update(
            mc.deltaTracker.realtimeDeltaTicks / SharedConstants.TICKS_PER_SECOND,
            LuminaConfig.autoExposure,
            LuminaConfig.exposureCompensation.toFloat(),
        )
        if (Lumina.dlssLoaded) {
            DLSSIntegration.updateExposure(currentExposure)
        }

        val cameraPosition = mc.gameRenderer.mainCamera().position()
        val renderDistanceBlocks = mc.options.effectiveRenderDistance * SectionPos.SECTION_SIZE
        val terrainReady = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_RECLAIM).use {
            TerrainAccel.beginFrame()
        }
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val textureArray = HardwarePathTracer.prepareTextureArray(blockAtlas)
        val capture = if (!frozen && terrainReady) {
            textureArray?.retireClosedViews()?.let(features::retireTextures)
            textureArray?.pollPendingMaterials()?.let(features::retireTextures)
            TerrainAccel.readRequests(terrain)
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD).use { terrain.update(cameraPosition) }
            textureArray?.let { featureCapture.frame(mc, cameraPosition, it) }
        } else null

        mc.gameRenderer.mainCamera().getViewRotationMatrix(scratchViewToWorld).invert()
        scratchBaseProjection.set(levelState.cameraRenderState.projectionMatrix)
        if (!projectionCaptured) levelProjectionMatrix.set(scratchBaseProjection)
        effectiveEyeInView(scratchBaseProjection, levelProjectionMatrix, scratchViewEyeOffset, scratchInvMat)
        if (projectionCaptured && scratchBaseProjection.m23() != 0f) {
            val wScale = -scratchBaseProjection.m23()
            overlayDepthJitterX = 0.5f * (scratchBaseProjection.m20() - levelProjectionMatrix.m20()) / wScale
            overlayDepthJitterY = 0.5f * (scratchBaseProjection.m21() - levelProjectionMatrix.m21()) / wScale
        } else {
            overlayDepthJitterX = 0f
            overlayDepthJitterY = 0f
        }
        val materialAtlas = PbrMaterialAtlases.textureView
        val materialLookup = PbrMaterialAtlases.lookupView
        if (terrainReady && !frozen) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL).use {
            TerrainAccel.frame(
                terrain, cameraPosition, renderDistanceBlocks,
                features = features, capture = capture,
                worldFeaturesVisible = ReferenceScenario.worldFeaturesVisible,
            )
        }
        val anchor = TerrainAccel.worldAnchor()
        if (anchor == null) {
            HardwarePathTracer.skipFrame("no world anchor yet")
            pendingHistoryReset.set(true)
            tracedLastFrame = false
            if (replaceRaster) clearColor(color.texture())
            return
        }
        scratchHwCameraOffset.set(
            (cameraPosition.x - anchor.blockX).toFloat(),
            (cameraPosition.y - anchor.blockY).toFloat(),
            (cameraPosition.z - anchor.blockZ).toFloat(),
        )
        val meter = exposureMeter
        val post = postProcessPass
        val tonemapOperator = LuminaConfig.tonemapOperator.ordinal
        val bloomStrength = LuminaConfig.bloom.toFloat()
        val headroom = HdrDisplay.headroomRatio()
        val giUsed = if (materialAtlas != null && materialLookup != null) {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI).use {
                HardwarePathTracer.render(
                    PathTraceFrame(
                        materialAtlas = materialAtlas,
                        materialLookup = materialLookup,
                        blockAtlas = blockAtlas,
                        width = renderWidth,
                        height = renderHeight,
                        viewToWorld = scratchViewToWorld,
                        projection = levelProjectionMatrix,
                        currentSectionX = anchor.sectionX,
                        currentSectionY = anchor.sectionY,
                        currentSectionZ = anchor.sectionZ,
                        anchorVersion = anchor.version,
                        cameraOffset = scratchHwCameraOffset,
                        viewEyeOffset = scratchViewEyeOffset,
                        skylight = skylight,
                        frameIndex = frameIndex,
                        maxBounces = LuminaConfig.maxBounces,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        accelMaxDistance = renderDistanceBlocks.toFloat(),
                        transparentIor = LuminaConfig.transparentIor.toFloat(),
                        samplesPerPixel = LuminaConfig.samplesPerPixel,
                        russianRoulette = LuminaConfig.russianRoulette,
                        specularReprojection = if (upscaling) DLSSIntegration.specularReprojection() else null,
                        neeAtScene = terrain,
                        featureLightArena = features.lightArena,
                        dynamicEmitters = features.dynamicEmitters,
                        featureTextureSize = features.textureSize,
                        closedFeatureTextures = features.drainClosedTextures(),
                        visualRevision = TerrainAccel.visualRevision(),
                        cameraInWater = mc.gameRenderer.mainCamera().getFluidInCamera() == FogType.WATER,
                        mipBias = rasterMipBias(LuminaConfig.mipBias, upscaling, renderWidth, outputWidth ?: renderWidth),
                        rainWetness = snapshot?.rainWetness ?: liveWetness,
                        waveTicks = snapshot?.waveTicks ?: liveWaveTicks,
                        upscaling = upscaling,
                    ),
                    overlayDepth = overlayDepthRequested || sceneDepth != null,
                    captureRadiance = ReferenceScenario.wantsRadiance(),
                    onRendered = ReferenceScenario::rendered,
                    rrDisplay = if (directRrOutput) rrDisplay else null,
                    onPostTrace = { commandBuffer, storageOutput, w, h ->
                        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_EXPOSURE).use {
                            meter?.record(commandBuffer, storageOutput, exposureState.generation)
                        }
                        if (replaceRaster && post != null && !directRrOutput) {
                            LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_COMPOSITE).use {
                                if (upscaling) {
                                    val sdr = sdrOutput?.ensure(commandBuffer, w, h) ?: return@use
                                    post.recordToSdr(
                                        commandBuffer, storageOutput,
                                        ImageBinding(sdr.view, sdr.image, VK10.VK_FORMAT_R8G8B8A8_UNORM),
                                        w, h, currentExposure, tonemapOperator, bloomStrength,
                                    )
                                    copyImageToGeneral(commandBuffer, sdr.image, requireBinding(color).image, w, h)
                                } else {
                                    post.recordToLinear(
                                        commandBuffer, storageOutput, w, h,
                                        currentExposure, headroom, tonemapOperator, bloomStrength,
                                    )
                                }
                            }
                        }
                    },
                    onSubmitted = { token -> meter?.submitted(token) },
                )
            }
        } else HardwarePathTracer.skipFrame("PBR material atlases are not loaded")
        if (giUsed && snapshot != null) snapshot.settled = true
        overlayDepthReady = giUsed && overlayDepthRequested
        tracedLastFrame = giUsed
        if (!giUsed) {
            pendingHistoryReset.set(true)
            if (replaceRaster) clearColor(color.texture())
        } else if (replaceRaster) {
            if (!directRrOutput && !upscaling && post != null) {
                hasWorldLinear = true
            }
            if (sceneDepth != null) {
                val context = VulkanContext.getCurrent()
                val source = HardwarePathTracer.lastOverlayDepth
                if (context != null && source != null) {
                    LuminaFrameProfiler.gpu(LuminaFrameProfiler.Zone.GPU_OVERLAY_DEPTH).use {
                        OverlayDepth.copyTracedDepth(context, source, sceneDepth)
                    }
                }
            }
            if (upscaling && consumeHistoryReset()) DLSSIntegration.requestHistoryReset()
        }
    }

    fun requestHistoryReset() {
        HardwarePathTracer.resetReference()
        pendingHistoryReset.set(true)
    }

    internal fun consumeHistoryReset(): Boolean = pendingHistoryReset.getAndSet(false)

    /** Applies [change] now, or after the frozen reference image is released. */
    private fun whenLive(change: () -> Unit) {
        val frozen = referenceSnapshot?.takeIf { it.settled }
        if (frozen != null) frozen.deferred += change else change()
    }

    fun markBlockChanged(level: ClientLevel, pos: BlockPos, hasBlockEntity: Boolean = false) {
        val immutable = pos.immutable()
        whenLive {
            if (LuminaConfig.enabled) terrain.markBlockChanged(level, immutable)
            features.onBlockChanged(immutable, hasBlockEntity)
        }
    }

    fun markBlockEntityChanged(level: ClientLevel?, pos: BlockPos) {
        if (level == null || mc.level !== level) return
        val immutable = pos.immutable()
        whenLive { features.onBlockEntityData(immutable) }
    }

    fun markBlockEvent(level: ClientLevel?, pos: BlockPos) {
        if (level == null || mc.level !== level) return
        val immutable = pos.immutable()
        whenLive { features.onBlockEvent(immutable) }
    }

    fun markEntityChanged(level: ClientLevel?, entityId: Int) {
        if (level == null || mc.level !== level) return
        whenLive { features.onEntityWake(entityId) }
    }

    fun markMapDataChanged(level: ClientLevel?, mapId: Int) {
        if (level == null || mc.level !== level) return
        whenLive { features.onMapDataChanged(mapId) }
    }

    fun loadColumn(level: ClientLevel, x: Int, z: Int) = whenLive {
        terrain.loadColumn(level, x, z)
        features.onColumnLoad(x, z)
    }

    fun unloadColumn(level: ClientLevel, x: Int, z: Int) = whenLive {
        terrain.unloadColumn(level, x, z)
        features.onColumnUnload(x, z)
    }

    fun dropUnloadedColumns(level: ClientLevel) = whenLive {
        terrain.dropUnloadedColumns(level)
        features.onDropUnloadedColumns(level)
    }

    private fun syncReferenceSnapshot(
        sunAngleRadians: Float, rainWetness: Float, waveTicks: Float,
    ): ReferenceSnapshot? {
        val existing = referenceSnapshot
        if (LuminaConfig.enabled && LuminaConfig.referenceMode) {
            return existing
                ?: ReferenceSnapshot(sunAngleRadians, rainWetness, waveTicks).also { referenceSnapshot = it }
        }
        if (existing != null) {
            referenceSnapshot = null
            if (mc.level != null) existing.deferred.forEach { it() }
        }
        return null
    }

    fun isSectionTraceable(pos: BlockPos): Boolean {
        val level = mc.level ?: return false
        return terrain.isSectionTraceable(level, pos)
    }

    fun invalidateGeometryEpoch() {
        referenceSnapshot = null
        requestHistoryReset()
        HardwarePathTracer.invalidate()
        FeatureShapes.clear()
        terrain.rebuildAll()
        features.invalidateAll()
        TerrainAccel.invalidate(terrain)
    }

    internal fun terrainQueuedPacketBytes(): Long = terrain.queuedPacketBytes()

    fun onLevelChange(newLevel: ClientLevel?) {
        referenceSnapshot = null
        tracedLastFrame = false
        hasWorldLinear = false
        features.onLevelChange(newLevel)
        exposureState.reset()
        requestHistoryReset()
        projectionCaptured = false
        terrain.onLevelChange(newLevel)
        if (newLevel == null) {
            sdrOutput?.retire()
            FeatureShapes.clear()
            HardwarePathTracer.releaseWorldResources()
            TerrainAccel.releaseWorld(terrain)
        } else {
            HardwarePathTracer.invalidate()
            TerrainAccel.invalidate(terrain)
        }
    }

    private fun clearColor(texture: GpuTexture) {
        RenderSystem.getDevice().createCommandEncoder().clearColorTexture(texture, TRANSPARENT_CLEAR_COLOR)
    }

    private fun copyImageToGeneral(
        commandBuffer: VkCommandBuffer,
        source: Long,
        destination: Long,
        width: Int,
        height: Int,
    ) {
        val anyAccess = VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT
        commandBuffer.imageBarriers(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            listOf(
                ImageTransition(
                    source, VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
                ),
                ImageTransition(
                    destination, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    anyAccess, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                ),
            ),
        )
        commandBuffer.copyImage(
            source, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            destination, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            width, height,
        )
        commandBuffer.imageBarriers(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            listOf(
                ImageTransition(
                    source, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                ),
                ImageTransition(
                    destination, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, anyAccess,
                ),
            ),
        )
    }

    fun waitForRenderPearl() {
        val encoder = (RenderSystem.tryGetDevice() ?: return).createCommandEncoder()
        check((encoder as? FrontendCommandEncoder)?.isInRenderPass != true) {
            "Cannot drain RenderPearl during a render pass"
        }
        val submits = if (VulkanContext.getCurrent() != null)
            VulkanCommandEncoder.MAX_SUBMITS_IN_FLIGHT else 1
        repeat(submits) { encoder.submit() }
        TerrainAccel.waitForDeviceIdle()
    }
}

private class ReferenceSnapshot(
    val sunAngleRadians: Float,
    val rainWetness: Float,
    val waveTicks: Float,
    var settled: Boolean = false,
) {
    val deferred = ArrayList<() -> Unit>()
}

internal val TRANSPARENT_CLEAR_COLOR = Vector4f(0f, 0f, 0f, 0f)

internal fun rasterMipBias(enabled: Boolean, upscaling: Boolean, renderWidth: Int, displayWidth: Int): Float {
    if (!enabled || !upscaling || renderWidth <= 0 || displayWidth <= 0 || renderWidth > displayWidth) return 0f
    return (log2(renderWidth.toDouble() / displayWidth) - 1.0).toFloat()
}

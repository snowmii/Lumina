package me.snowmii.lumina

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.frontend.FrontendCommandEncoder
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.debug.ReferenceScenario
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.accel.features.FeatureCapture
import me.snowmii.lumina.engine.accel.features.FeatureScene
import me.snowmii.lumina.engine.accel.features.GpuPoseStream
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.gi.PathTraceFrame
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.Pipelines
import me.snowmii.lumina.frame.RainWetness
import me.snowmii.lumina.frame.Skylight
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.material.FogType
import net.minecraft.world.phys.AABB
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log2

internal fun effectiveEyeInView(
    baseProjection: Matrix4f,
    renderedProjection: Matrix4f,
    target: Vector3f = Vector3f(),
    scratch: Matrix4f = Matrix4f(),
): Vector3f = scratch.set(baseProjection).invert().mul(renderedProjection).invert().transformPosition(target.set(0f, 0f, 0f))

class LuminaRenderer {
    private val featureCapture = FeatureCapture()
    private val features = FeatureScene()
    private val mc get() = Minecraft.getInstance()
    private val terrain = TerrainSections()
    private var width = 0
    private var height = 0
    private var targets: Target? = null
    var frameIndex = 0
        private set
    var tracedLastFrame = false
    private val levelProjectionMatrix = Matrix4f()
    private val rainWetness = RainWetness()
    private var projectionCaptured = false
    private var overlayDepthRequested = false
    private var overlayDepthReady = false
    private var overlayDepthJitterX = 0f
    private var overlayDepthJitterY = 0f

    private val pendingHistoryReset = AtomicBoolean(false)
    private var referenceSnapshot: ReferenceSnapshot? = null

    fun isReferenceFrozen(): Boolean = referenceSnapshot?.settled == true

    private val scratchViewToWorld = Matrix4f()
    private val scratchBaseProjection = Matrix4f()
    private val scratchHwCameraOffset = Vector3f()
    private val scratchViewEyeOffset = Vector3f()
    private val scratchInvMat = Matrix4f()

    fun beginWorldFrame() {
        frameIndex++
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
        val depth = target.depthTextureView ?: return false
        return HardwarePathTracer.copyOverlayDepth(depth, overlayDepthJitterX, overlayDepthJitterY)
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
        val sceneDepth = target.depthTextureView.takeIf { outputWidth != null && replaceRaster }
        val currentTargets = ensureTargets(color.getWidth(0), color.getHeight(0))
        val levelState = mc.gameRenderer.gameRenderState().levelRenderState
        val hasSkyLight = mc.level?.dimensionType()?.hasSkyLight() ?: true
        val currentFrameIndex = frameIndex
        val liveSunAngleRadians = mc.gameRenderer.mainCamera().attributeProbe()
            .getValue(EnvironmentAttributes.SUN_ANGLE, levelState.worldPartialTicks) * (Math.PI / 180.0).toFloat()
        val rainLevel = if (LuminaConfig.wetSurfaces) mc.level?.getRainLevel(1f) ?: 0f else 0f
        val snapshot = syncReferenceSnapshot(liveSunAngleRadians, rainLevel)
        val frozen = snapshot?.settled == true
        val sunAngleRadians = snapshot?.sunAngleRadians ?: liveSunAngleRadians
        val skylight = if (hasSkyLight) Skylight.forFrame(currentFrameIndex, sunAngleRadians) else Skylight.NO_SKYLIGHT
        HardwarePathTracer.pollExposure()
        LuminaExposure.update(mc.deltaTracker.realtimeDeltaTicks / SharedConstants.TICKS_PER_SECOND)
        if (Lumina.dlssLoaded) {
            DLSSIntegration.updateExposure(LuminaExposure.currentExposure)
        }

        val cameraPosition = mc.gameRenderer.mainCamera().position()
        val renderDistanceBlocks = mc.options.effectiveRenderDistance * SectionPos.SECTION_SIZE
        val terrainReady = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_RECLAIM).use {
            TerrainAccel.beginFrame(terrain)
        }
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val capture = if (!frozen) {
            val textures = if (terrainReady) HardwarePathTracer.prepareTextureArray(blockAtlas, mc.atlasManager) else null
            textures?.retireClosedViews()?.let(features::retireTextures)
            textures?.pollPendingMaterials()?.let(features::retireTextures)
            if (terrainReady) {
                TerrainAccel.readRequests(terrain)
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD).use { terrain.update(cameraPosition) }
            }
            textures?.let { featureCapture.frame(mc, cameraPosition, it) }
        } else null

        mc.gameRenderer.mainCamera().getViewRotationMatrix(scratchViewToWorld).invert()
        scratchBaseProjection.set(mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.projectionMatrix)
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
        val noisy = currentTargets.view
        val materialAtlas = PbrMaterialAtlases.textureView
        val materialLookup = PbrMaterialAtlases.lookupView
        if (terrainReady && !frozen) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL).use {
            val viewer = capture?.viewerEntity
            val selfMode = if (viewer != null && viewer === mc.player) LuminaConfig.selfMode else SelfMode.LIGHTING_ONLY
            TerrainAccel.frame(
                terrain, cameraPosition, renderDistanceBlocks, features, capture, selfMode,
                worldFeaturesVisible = ReferenceScenario.worldFeaturesVisible,
            )
        }
        val anchor = TerrainAccel.worldAnchor()
        if (anchor == null) {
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
        val currentRainWetness = snapshot?.rainWetness ?: rainWetness.update(
            rainLevel, mc.level?.levelData?.gameTime ?: 0L,
            LuminaConfig.rainSoakMinutes * 60f, LuminaConfig.rainDryMinutes * 60f,
        )
        val giUsed = if (materialAtlas != null && materialLookup != null) {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI).use {
                HardwarePathTracer.render(
                    PathTraceFrame(
                        materialAtlas = materialAtlas,
                        materialLookup = materialLookup,
                        blockAtlas = blockAtlas,
                        output = noisy,
                        width = width,
                        height = height,
                        viewToWorld = scratchViewToWorld,
                        projection = levelProjectionMatrix,
                        currentSectionX = anchor.sectionX,
                        currentSectionY = anchor.sectionY,
                        currentSectionZ = anchor.sectionZ,
                        anchorVersion = anchor.version,
                        cameraOffset = scratchHwCameraOffset,
                        viewEyeOffset = scratchViewEyeOffset,
                        skylight = skylight,
                        frameIndex = currentFrameIndex,
                        maxBounces = LuminaConfig.maxBounces,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        accelMaxDistance = renderDistanceBlocks.toFloat(),
                        transparentIor = LuminaConfig.transparentIor.toFloat(),
                        samplesPerPixel = LuminaConfig.samplesPerPixel,
                        russianRoulette = LuminaConfig.russianRoulette,
                        specularReprojection = if (outputWidth != null) {
                            DLSSIntegration.specularReprojection()
                        } else null,
                        neeAtScene = terrain,
                        dynamicEmitters = features.dynamicEmitters,
                        visualRevision = TerrainAccel.visualRevision(),
                        cameraInWater = mc.gameRenderer.mainCamera().getFluidInCamera() == FogType.WATER,
                        mipBias = rasterMipBias(LuminaConfig.mipBias, outputWidth != null, width, outputWidth ?: width),
                        rainWetness = currentRainWetness,
                        upscaling = outputWidth != null,
                    ),
                    overlayDepth = overlayDepthRequested || sceneDepth != null,
                    captureRadiance = ReferenceScenario.wantsRadiance(),
                    onRendered = ReferenceScenario::rendered,
                )
            }
        } else false
        if (giUsed && snapshot != null) snapshot.settled = true
        overlayDepthReady = giUsed && overlayDepthRequested
        tracedLastFrame = giUsed
        if (!giUsed) {
            pendingHistoryReset.set(true)
            if (replaceRaster) clearColor(color.texture())
        } else if (replaceRaster) {
            if (sceneDepth != null) HardwarePathTracer.copyOverlayDepth(sceneDepth)
            if (outputWidth != null && consumeHistoryReset()) DLSSIntegration.requestHistoryReset()
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.COMPOSITE).use {
                LuminaFrameProfiler.gpu(LuminaFrameProfiler.Zone.GPU_COMPOSITE).use {
                    compositeToMain(color, noisy)
                }
            }
        }
    }

    fun requestHistoryReset() {
        HardwarePathTracer.resetReference()
        pendingHistoryReset.set(true)
    }

    internal fun consumeHistoryReset(): Boolean = pendingHistoryReset.getAndSet(false)

    fun markBlockChanged(level: ClientLevel, pos: BlockPos) {
        val frozen = referenceSnapshot?.takeIf { it.settled }
        if (frozen != null) frozen.editedBlocks.add(pos.immutable())
        else {
            if (LuminaConfig.enabled) terrain.markBlockChanged(level, pos)
            features.onBlockChanged(pos)
        }
    }

    fun markBlockEntityChanged(level: ClientLevel?, pos: BlockPos) {
        if (level == null || mc.level !== level) return
        val frozen = referenceSnapshot?.takeIf { it.settled }
        if (frozen != null) frozen.editedBlockEntities.add(pos.immutable())
        else features.onBlockChanged(pos)
    }

    fun loadColumn(level: ClientLevel, x: Int, z: Int) {
        val frozen = referenceSnapshot?.takeIf { it.settled }
        if (frozen != null) {
            val packed = ChunkPos.pack(x, z)
            frozen.unloadedColumns.remove(packed)
            frozen.loadedColumns.add(packed)
        } else {
            terrain.loadColumn(level, x, z)
            features.onColumnLoad(x, z)
        }
    }

    fun unloadColumn(level: ClientLevel, x: Int, z: Int) {
        val frozen = referenceSnapshot?.takeIf { it.settled }
        if (frozen != null) {
            val packed = ChunkPos.pack(x, z)
            frozen.loadedColumns.remove(packed)
            frozen.unloadedColumns.add(packed)
        } else {
            terrain.unloadColumn(level, x, z)
            features.onColumnUnload(x, z)
        }
    }

    fun dropUnloadedColumns(level: ClientLevel) {
        val frozen = referenceSnapshot?.takeIf { it.settled }
        if (frozen != null) frozen.dropUnloaded = true
        else {
            terrain.dropUnloadedColumns(level)
            features.onDropUnloadedColumns(level)
        }
    }

    private fun syncReferenceSnapshot(sunAngleRadians: Float, rainLevel: Float): ReferenceSnapshot? {
        val wantFreeze = LuminaConfig.enabled && LuminaConfig.referenceMode
        val existing = referenceSnapshot
        if (wantFreeze) {
            if (existing != null) return existing
            val initialWetness = rainWetness.update(
                rainLevel, mc.level?.levelData?.gameTime ?: 0L,
                LuminaConfig.rainSoakMinutes * 60f, LuminaConfig.rainDryMinutes * 60f,
            )
            return ReferenceSnapshot(sunAngleRadians, initialWetness).also { referenceSnapshot = it }
        }
        if (existing != null) {
            referenceSnapshot = null
            replayReferenceSnapshot(existing)
        }
        return null
    }

    private fun replayReferenceSnapshot(snapshot: ReferenceSnapshot) {
        val level = mc.level ?: return
        val unloaded = snapshot.unloadedColumns.iterator()
        while (unloaded.hasNext()) {
            val packed = unloaded.nextLong()
            val cx = ChunkPos.getX(packed)
            val cz = ChunkPos.getZ(packed)
            terrain.unloadColumn(level, cx, cz)
            features.onColumnUnload(cx, cz)
        }
        if (snapshot.dropUnloaded) {
            terrain.dropUnloadedColumns(level)
            features.onDropUnloadedColumns(level)
        }
        val loaded = snapshot.loadedColumns.iterator()
        while (loaded.hasNext()) {
            val packed = loaded.nextLong()
            val cx = ChunkPos.getX(packed)
            val cz = ChunkPos.getZ(packed)
            terrain.loadColumn(level, cx, cz)
            features.onColumnLoad(cx, cz)
        }
        for (pos in snapshot.editedBlocks) {
            terrain.markBlockChanged(level, pos)
            features.onBlockChanged(pos)
        }
        for (pos in snapshot.editedBlockEntities) {
            features.onBlockChanged(pos)
        }
    }

    fun isSectionTraceable(pos: BlockPos): Boolean {
        val level = mc.level ?: return false
        return terrain.isSectionTraceable(level, pos)
    }

    fun isFeatureReachable(box: AABB): Boolean = terrain.isFeatureReachable(box)

    fun invalidateGeometryEpoch() {
        referenceSnapshot = null
        requestHistoryReset()
        HardwarePathTracer.invalidate()
        GpuPoseStream.clearCaches()
        terrain.rebuildAll()
        features.invalidateStaticSections()
        TerrainAccel.invalidate(terrain)
    }

    internal fun terrainQueuedPacketBytes(): Long = terrain.queuedPacketBytes()

    fun onLevelChange(newLevel: ClientLevel?) {
        referenceSnapshot = null
        tracedLastFrame = false
        features.onLevelChange(newLevel)
        LuminaExposure.reset()
        requestHistoryReset()
        projectionCaptured = false
        terrain.onLevelChange(newLevel)
        if (newLevel == null) {
            GpuPoseStream.clearCaches()
            val hadTargets = targets != null
            closeTargets()
            if (hadTargets) waitForRenderPearl()
            HardwarePathTracer.releaseWorldResources()
            TerrainAccel.releaseWorld(terrain)
        } else {
            HardwarePathTracer.invalidate()
            targets?.let { clearColor(it.texture) }
            TerrainAccel.invalidate(terrain)
        }
    }

    private fun clearColor(texture: GpuTexture) {
        RenderSystem.getDevice().createCommandEncoder().clearColorTexture(texture, Vector4f())
    }

    fun waitForRenderPearl() {
        val device = runCatching { RenderSystem.getDevice() }.getOrNull() ?: return
        val encoder = runCatching { device.createCommandEncoder() }.getOrNull() ?: return
        check((encoder as? FrontendCommandEncoder)?.isInRenderPass != true) {
            "Cannot drain RenderPearl during a render pass"
        }
        val submits = if (VulkanContext.getCurrent() != null)
            VulkanCommandEncoder.MAX_SUBMITS_IN_FLIGHT else 1
        repeat(submits) { encoder.submit() }
        waitForGpuIdle()
    }

    fun waitForGpuIdle() {
        TerrainAccel.waitForDeviceIdle()
    }

    private fun compositeToMain(color: GpuTextureView, noisy: GpuTextureView) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        val exposureBuffer = LuminaExposure.buffer()
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina guide preview" }, color, Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(Pipelines.PREVIEW))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", noisy, sampler)
            it.setUniform("LuminaExposureSettings", exposureBuffer)
            it.draw(3, 1, 0, 0)
        }
    }

    private fun ensureTargets(newWidth: Int, newHeight: Int): Target {
        val existing = targets
        if (newWidth == width && newHeight == height && existing != null) return existing
        closeTargets()
        width = newWidth
        height = newHeight
        val newTargets = Target("NoisyColor", GpuFormat.RGBA16_FLOAT, width, height)
        targets = newTargets
        return newTargets
    }

    private fun closeTargets() {
        targets?.close()
        targets = null
    }

}

private class ReferenceSnapshot(
    val sunAngleRadians: Float,
    val rainWetness: Float,
    var settled: Boolean = false,
) {
    val editedBlocks = ArrayList<BlockPos>()
    val editedBlockEntities = ArrayList<BlockPos>()
    val loadedColumns = LongOpenHashSet()
    val unloadedColumns = LongOpenHashSet()
    var dropUnloaded = false
}

private class Target(label: String, format: GpuFormat, width: Int, height: Int) : AutoCloseable {
    val texture: GpuTexture = RenderSystem.getDevice().createTexture(
        "Lumina $label",
        GpuTexture.USAGE_TEXTURE_BINDING or GpuTexture.USAGE_RENDER_ATTACHMENT or GpuTexture.USAGE_COPY_DST,
        format,
        width,
        height,
        1,
        1
    )
    val view: GpuTextureView = RenderSystem.getDevice().createTextureView(texture)

    override fun close() {
        view.close()
        texture.close()
    }
}

internal fun rasterMipBias(enabled: Boolean, upscaling: Boolean, renderWidth: Int, displayWidth: Int): Float {
    if (!enabled || !upscaling || renderWidth <= 0 || displayWidth <= 0 || renderWidth > displayWidth) return 0f
    return (log2(renderWidth.toDouble() / displayWidth) - 1.0).toFloat()
}

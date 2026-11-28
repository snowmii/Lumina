package me.snowmii.lumina

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.frontend.FrontendCommandEncoder
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.FeatureScene
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.gi.PathTraceFrame
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.GuideFrame
import me.snowmii.lumina.frame.Pipelines
import me.snowmii.lumina.frame.RainWetness
import me.snowmii.lumina.frame.Skylight
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.SharedConstants
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.material.FogType
import net.minecraft.world.level.saveddata.maps.MapId
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import java.util.*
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
    private val levelProjectionMatrix = Matrix4f()
    private val rainWetness = RainWetness()
    private var projectionCaptured = false
    private var overlayDepthRequested = false
    private var overlayDepthReady = false
    private var overlayDepthJitterX = 0f
    private var overlayDepthJitterY = 0f

    private val pendingHistoryReset = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingSceneDump = java.util.concurrent.atomic.AtomicBoolean(false)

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
        Lumina.guides = null
        val target = mc.gameRenderer.mainRenderTarget()
        val color = target.colorTextureView ?: return
        val currentTargets = ensureTargets(color.getWidth(0), color.getHeight(0))
        val levelState = mc.gameRenderer.gameRenderState().levelRenderState
        val hasSkyLight = mc.level?.dimensionType()?.hasSkyLight() ?: true
        val currentFrameIndex = frameIndex
        val sunAngleRadians = mc.gameRenderer.mainCamera().attributeProbe()
            .getValue(EnvironmentAttributes.SUN_ANGLE, levelState.worldPartialTicks) * (Math.PI / 180.0).toFloat()
        val skylight = if (hasSkyLight) Skylight.forFrame(currentFrameIndex, sunAngleRadians) else Skylight.NO_SKYLIGHT
        HardwarePathTracer.pollExposure()
        LuminaExposure.update(mc.deltaTracker.realtimeDeltaTicks / SharedConstants.TICKS_PER_SECOND)
        if (Lumina.mcDlssLoaded) {
            DLSSIntegration.updateExposure(LuminaExposure.currentExposure)
            DLSSIntegration.updateTonemapOperator(LuminaConfig.tonemapOperator.ordinal)
        }

        val cameraPosition = mc.gameRenderer.mainCamera().position()
        val renderDistanceBlocks = mc.options.effectiveRenderDistance * SectionPos.SECTION_SIZE
        val terrainReady = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_RECLAIM).use {
            TerrainAccel.beginFrame(terrain)
        }
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val textures = if (terrainReady) HardwarePathTracer.prepareTextureArray(blockAtlas, mc.atlasManager) else null
        val closedTextureIndices = textures?.retireClosedViews()
        if (closedTextureIndices != null && closedTextureIndices.isNotEmpty()) {
            TerrainAccel.invalidateFeatureTextures(closedTextureIndices)
            features.invalidateTextures(closedTextureIndices)
        }
        val capture = textures?.let { featureCapture.frame(mc, cameraPosition, it) }
        if (terrainReady) {
            TerrainAccel.readRequests(terrain)
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD).use { terrain.update(cameraPosition) }
        }

        mc.gameRenderer.mainCamera().getViewRotationMatrix(scratchViewToWorld).invert()
        scratchBaseProjection.set(mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.projectionMatrix)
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
        if (terrainReady) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL).use {
            TerrainAccel.frame(terrain, cameraPosition, renderDistanceBlocks, features, capture)
        }
        if (pendingSceneDump.getAndSet(false)) {
            me.snowmii.lumina.debug.FeatureSceneDump.write(mc, features, terrain, capture, textures)
        }
        val anchor = TerrainAccel.worldAnchor()
        if (anchor == null) {
            HardwareRaySupport.lastGiverTakerHardware = false
            if (Lumina.skipsWorldRaster()) clearColor(color.texture())
            return
        }
        scratchHwCameraOffset.set(
            (cameraPosition.x - anchor.blockX).toFloat(),
            (cameraPosition.y - anchor.blockY).toFloat(),
            (cameraPosition.z - anchor.blockZ).toFloat(),
        )
        val rainLevel = if (LuminaConfig.wetSurfaces) mc.level?.getRainLevel(1f) ?: 0f else 0f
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
                        takerMaxBounces = LuminaConfig.takerMaxBounces,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        accelMaxDistance = renderDistanceBlocks.toFloat(),
                        transparentIor = LuminaConfig.transparentIor.toFloat(),
                        takerSamplesPerPixel = LuminaConfig.takerSamplesPerPixel,
                        russianRoulette = LuminaConfig.russianRoulette,
                        specularReprojection = if (Lumina.mcDlssLoaded) {
                            DLSSIntegration.specularReprojection()
                        } else null,
                        rrHistoryReset = Lumina.mcDlssLoaded && DLSSIntegration.rrHistoryReset(),
                        neeAtScene = terrain,
                        visualRevision = TerrainAccel.visualRevision(),
                        cameraInWater = mc.gameRenderer.mainCamera().getFluidInCamera() == FogType.WATER,
                        mipBias = currentMipBias(width),
                        rainWetness = rainWetness.update(
                            rainLevel, mc.level?.levelData?.gameTime ?: 0L,
                            LuminaConfig.rainSoakMinutes * 60f, LuminaConfig.rainDryMinutes * 60f,
                        ),
                    ),
                    overlayDepth = overlayDepthRequested,
                )
            }
        } else false
        overlayDepthReady = giUsed && overlayDepthRequested
        HardwareRaySupport.lastGiverTakerHardware = giUsed
        if (Lumina.accelDebugVisible()) return
        val repeatPreviousTrace = !giUsed && HardwarePathTracer.lastDirectGuides != null
        if (!giUsed && !repeatPreviousTrace) {
            clearColor(color.texture())
            return
        }

        val resetDlss = consumeHistoryReset()
        val directGuides = (HardwarePathTracer.lastDirectGuides as? me.snowmii.dlss.api.RayReconstructionGuides)?.copy(resetHistory = resetDlss)
        val guideFrame = GuideFrame(
            width = width,
            height = height,
            noisyColor = noisy,
            resetHistory = resetDlss,
            directGuides = directGuides,
        )
        Lumina.guides = guideFrame
        val compositePreview = !Lumina.mcDlssLoaded || DLSSIntegration.shouldCompositePreview(guideFrame)
        if (compositePreview) {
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

    fun requestSceneDump() {
        pendingSceneDump.set(true)
    }

    fun flushPendingSceneDump() {
        if (pendingSceneDump.getAndSet(false)) {
            me.snowmii.lumina.debug.FeatureSceneDump.write(mc, features, terrain, null, null)
        }
    }

    internal fun consumeHistoryReset(): Boolean = pendingHistoryReset.getAndSet(false)

    fun markBlockChanged(level: ClientLevel, pos: BlockPos) {
        if (LuminaConfig.enabled) {
            terrain.markBlockChanged(level, pos)
            features.markBlockChanged(level, pos)
        }
    }

    fun markBlockEntityDirty(entity: BlockEntity) = features.markBlockEntityDirty(entity)

    fun markEntityDirty(entityId: Int) = features.markEntityDirty(entityId)

    fun tryKeepSettledEntity(entity: Entity, camera: Camera, partialTicks: Float): Boolean =
        features.tryKeepSettledEntity(entity, camera, partialTicks, mc.levelRenderer.entityRenderDispatcher())

    fun markMapFramesDirty(mapId: MapId) = features.markMapFramesDirty(mapId)

    fun registerBlockEntity(entity: BlockEntity) = features.registerBlockEntity(entity)

    fun removeBlockEntity(pos: BlockPos) = features.removeBlockEntity(pos)

    fun loadColumn(level: ClientLevel, x: Int, z: Int) {
        terrain.loadColumn(level, x, z)
        features.loadColumn(level, x, z)
    }

    fun unloadColumn(level: ClientLevel, x: Int, z: Int) {
        terrain.unloadColumn(level, x, z)
        features.unloadColumn(level, x, z)
    }

    fun dropUnloadedColumns(level: ClientLevel) {
        terrain.dropUnloadedColumns(level)
        features.dropUnloadedColumns(level)
    }

    fun isSectionTraceable(pos: BlockPos): Boolean {
        val level = mc.level ?: return false
        return terrain.isSectionTraceable(level, pos)
    }

    fun invalidateGeometryEpoch() {
        requestHistoryReset()
        featureCapture.invalidateMeshes()
        features.invalidateMeshes()
        terrain.rebuildAll()
        TerrainAccel.invalidate(terrain)
    }

    fun invalidateFeatureMeshes() {
        featureCapture.invalidateMeshes()
        features.invalidateMeshes()
        requestHistoryReset()
    }

    fun accelDebugSnapshot() = TerrainAccel.debugSnapshot(terrain)

    internal fun terrainQueuedPacketBytes(): Long = terrain.queuedPacketBytes()

    fun onLevelChange(newLevel: ClientLevel?) {
        featureCapture.invalidateMeshes()
        features.onLevelChange(newLevel)
        LuminaExposure.reset()
        requestHistoryReset()
        projectionCaptured = false
        terrain.onLevelChange(newLevel)
        if (newLevel == null) {
            val hadTargets = targets != null
            closeTargets()
            if (hadTargets) waitForRenderPearl()
            HardwarePathTracer.releaseWorldResources()
            TerrainAccel.releaseWorld(terrain)
        } else {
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

    private fun currentMipBias(renderWidth: Int): Float = rasterMipBias(
        LuminaConfig.mipBias,
        Lumina.mcDlssLoaded && DLSSIntegration.isUpscalingActive(),
        renderWidth,
        Minecraft.getInstance().window.width,
    )

    private fun compositeToMain(color: GpuTextureView, noisy: GpuTextureView) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina guide preview" }, color, Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(Pipelines.PREVIEW))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", noisy, sampler)
            it.setUniform("LuminaExposureSettings", LuminaExposure.buffer())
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
        Lumina.guides = null
        targets = newTargets
        return newTargets
    }

    private fun closeTargets() {
        targets?.close()
        targets = null
    }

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

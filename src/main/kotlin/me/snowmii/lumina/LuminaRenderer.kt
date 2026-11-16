package me.snowmii.lumina

import me.snowmii.lumina.frame.RainWetness
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.frontend.FrontendCommandEncoder
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import me.snowmii.lumina.engine.accel.HardwareRayScene
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.captureSectionMeshes
import me.snowmii.lumina.engine.gi.PathTraceFrame
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.level.material.FogType
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import java.util.Optional
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.GuideFrame
import me.snowmii.lumina.frame.Pipelines
import me.snowmii.lumina.frame.Skylight
import kotlin.math.log2

internal fun effectiveEyeInView(
    baseProjection: Matrix4f,
    renderedProjection: Matrix4f,
    target: Vector3f = Vector3f(),
    scratch: Matrix4f = Matrix4f(),
): Vector3f = scratch.set(baseProjection).invert().mul(renderedProjection).invert().transformPosition(target.set(0f, 0f, 0f))

class LuminaRenderer {
    private val mc get() = Minecraft.getInstance()
    private val hwRayScene = HardwareRayScene()
    private var width = 0
    private var height = 0
    private var targets: Target? = null
    var frameIndex = 0
        private set
    private val levelProjectionMatrix = Matrix4f()
    private val rainWetness = RainWetness()
    private var projectionCaptured = false

    private val pendingHistoryReset = java.util.concurrent.atomic.AtomicBoolean(false)

    private val scratchViewToWorld = Matrix4f()
    private val scratchBaseProjection = Matrix4f()
    private val scratchHwCameraOffset = Vector3f()
    private val scratchSkyColor = Vector3f()
    private val scratchViewEyeOffset = Vector3f()
    private val scratchInvMat = Matrix4f()

    fun beginWorldFrame() {
        frameIndex++
        projectionCaptured = false
    }

    fun captureProjection(projectionMatrix: Matrix4f) {
        if (projectionCaptured) return
        levelProjectionMatrix.set(projectionMatrix)
        projectionCaptured = true
    }

    fun render() {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.LUMINA).use {
            LuminaFrameProfiler.gpu(LuminaFrameProfiler.Zone.GPU_LUMINA).use { renderProfiled() }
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
        LuminaExposure.update()
        if (Lumina.mcDlssLoaded) {
            DLSSIntegration.updateExposure(LuminaExposure.currentExposure)
            DLSSIntegration.updateTonemapOperator(LuminaConfig.tonemapOperator.ordinal)
        }

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD).use { hwRayScene.upload() }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_RECLAIM).use {
            HardwareRayAcceleration.beginFrame()
        }

        if (hasSkyLight) {
            scratchSkyColor.set(0.45f, 0.65f, 1.0f)
        } else {
            scratchSkyColor.set(0f, 0f, 0f)
        }
        mc.gameRenderer.mainCamera().getViewRotationMatrix(scratchViewToWorld).invert()
        scratchBaseProjection.set(mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.projectionMatrix)
        effectiveEyeInView(scratchBaseProjection, levelProjectionMatrix, scratchViewEyeOffset, scratchInvMat)
        val cameraPosition = mc.gameRenderer.mainCamera().position()
        val noisy = currentTargets.view
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val materialAtlas = PbrMaterialAtlases.textureView
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL).use {
            HardwareRayAcceleration.prepare(hwRayScene, cameraPosition.x, cameraPosition.y, cameraPosition.z)
        }
        val anchor = HardwareRayAcceleration.worldAnchor()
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
        val giUsed = if (materialAtlas != null) {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI).use {
                HardwarePathTracer.render(
                    PathTraceFrame(
                        materialAtlas = materialAtlas,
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
                        skyColor = scratchSkyColor,
                        skylight = skylight,
                        frameIndex = currentFrameIndex,
                        takerMaxBounces = LuminaConfig.takerMaxBounces,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        accelMaxDistance = LuminaConfig.accelBlockRadius.toFloat(),
                        transparentIor = LuminaConfig.transparentIor.toFloat(),
                        takerSamplesPerPixel = LuminaConfig.takerSamplesPerPixel,
                        russianRoulette = LuminaConfig.russianRoulette,
                        specularReprojection = if (Lumina.mcDlssLoaded) {
                            DLSSIntegration.specularReprojection()
                        } else null,
                        rrHistoryReset = Lumina.mcDlssLoaded && DLSSIntegration.rrHistoryReset(),
                        neeAtScene = hwRayScene,
                        cameraInWater = mc.gameRenderer.mainCamera().getFluidInCamera() == FogType.WATER,
                        mipBias = currentMipBias(width),
                        rainWetness = rainWetness.update(
                            rainLevel, System.nanoTime(),
                            LuminaConfig.rainSoakMinutes * 60f, LuminaConfig.rainDryMinutes * 60f,
                        ),
                    )
                )
            }
        } else false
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

    internal fun consumeHistoryReset(): Boolean = pendingHistoryReset.getAndSet(false)

    fun markBlockChanged(pos: net.minecraft.core.BlockPos) {
        if (!LuminaConfig.enabled) return
        hwRayScene.markBlockChanged(pos)
        HardwarePathTracer.markBlockChanged(pos)
    }

    fun markSectionUncompiled(sectionKey: Long) {
        hwRayScene.markUncompiled(sectionKey)
    }

    fun markSectionCaptureStarted(sectionPos: SectionPos, sourceRevision: Long, lightEngine: net.minecraft.world.level.lighting.LevelLightEngine) {
        if (LuminaConfig.enabled && hwRayScene.wantsSection(sectionPos)) {
            hwRayScene.markCaptureStarted(sectionPos.asLong(), sourceRevision, lightEngine)
        }
    }

    fun isSectionTraceable(pos: net.minecraft.core.BlockPos): Boolean {
        val level = mc.level ?: return false
        return hwRayScene.isSectionTraceable(level, pos)
    }

    fun wantsSectionCapture(sectionPos: SectionPos): Boolean = LuminaConfig.enabled && hwRayScene.wantsSection(sectionPos)

    fun isCaptureLevel(lightEngine: net.minecraft.world.level.lighting.LevelLightEngine): Boolean =
        hwRayScene.isCaptureLevel(lightEngine)


    fun captureSection(
        sectionPos: SectionPos,
        region: RenderSectionRegion,
        results: SectionCompiler.Results,
        canonical: CanonicalCapture = CanonicalCapture.EMPTY,
    ) {
        if (!wantsSectionCapture(sectionPos)) return
        val effectiveCanonical = if (canonical.epoch == Long.MIN_VALUE) {
            canonical.copy(epoch = GeometryStore.epoch())
        } else canonical
        captureSectionMeshes(region, sectionPos.origin(), results, effectiveCanonical) { capture ->
            hwRayScene.capture(sectionPos, capture)
        }
    }

    fun captureSection(sectionPos: SectionPos, capture: me.snowmii.lumina.engine.geometry.SectionCapture) {
        if (LuminaConfig.enabled && hwRayScene.wantsSection(sectionPos)) hwRayScene.capture(sectionPos, capture)
    }

    fun refreshAccelRadius() {
        hwRayScene.refreshAccelRadius()
    }

    fun invalidateGeometryEpoch() {
        requestHistoryReset()
        HardwareRayAcceleration.invalidateForResourceReload()
        GeometryStore.clear()
        hwRayScene.invalidateGeometryEpoch()
    }

    fun reclaimReloadGeometry() = HardwareRayAcceleration.reclaimReloadGeometry()

    fun onLevelChange(newLevel: net.minecraft.client.multiplayer.ClientLevel?) {
        LuminaExposure.reset()
        requestHistoryReset()
        projectionCaptured = false
        hwRayScene.onLevelChange(newLevel)
        if (newLevel == null) {
            val hadTargets = targets != null
            closeTargets()
            if (hadTargets) waitForRenderPearl()
            HardwarePathTracer.releaseWorldResources()
        } else {
            targets?.let { clearColor(it.texture) }
        }
        HardwareRayAcceleration.invalidateForLevelChange(worldLeaving = newLevel == null)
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
        HardwareRayAcceleration.waitForDeviceIdle()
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

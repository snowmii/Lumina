package me.snowmii.lumina

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.ShaderType
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.frontend.FrontendCommandEncoder
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import me.snowmii.lumina.vk.VulkanContextRegistry
import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import me.snowmii.lumina.engine.accel.HardwareRayScene
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.captureSectionMeshes
import me.snowmii.lumina.engine.gi.GiverTakerFrame
import me.snowmii.lumina.engine.gi.HardwareGiverTakerGi
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.world.level.material.FogType
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import org.joml.Vector4fc
import java.util.HashMap
import java.util.IdentityHashMap
import java.util.Optional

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
    private var targets: RenderTargets? = null
    var frameIndex = 0
        private set
    private val sourcePipelines = IdentityHashMap<CompiledRenderPipeline, RenderPipeline>()
    private val sourcePipelinesByName = HashMap<String, RenderPipeline>()
    private val normalPipelines = IdentityHashMap<RenderPipeline, RenderPipeline>()
    private val levelProjectionMatrix = Matrix4f()
    private var projectionCaptured = false

    private val pendingHistoryReset = java.util.concurrent.atomic.AtomicBoolean(false)

    // Allocation-free scratch members for per-frame render passes
    private val scratchViewToWorld = Matrix4f()
    private val scratchBaseProjection = Matrix4f()
    private val scratchHwCameraOffset = Vector3f()
    private val scratchSkyColor = Vector3f()
    private val scratchViewEyeOffset = Vector3f()
    private val scratchInvMat = Matrix4f()
    private val scratchClearColor = Vector4f()
    private val clearNormalRoughness = Optional.of<Vector4fc>(Vector4f(0f, 0f, 1f, 1f))
    private val clearZeroVec4 = Optional.of<Vector4fc>(Vector4f(0f, 0f, 0f, 0f))

    fun beginWorldFrame() {
        frameIndex++
        projectionCaptured = false
        if (hwRayScene.hasDebugCapture && !mc.debugEntries.isCurrentlyEnabled(Lumina.BLAS_TRIANGLES_DEBUG)) {
            hwRayScene.clearDebugVertices()
        }
        targets?.let { RenderSystem.getDevice().createCommandEncoder().clearColorTexture(it.skyColor.texture, scratchClearColor) }
    }

    internal fun debugTriangleSnapshot(sectionKey: Long) =
        HardwareRayAcceleration.debugTriangleSnapshot(sectionKey, hwRayScene)

    fun skyColorTarget(width: Int, height: Int): GpuTextureView = ensureTargets(width, height).skyColor.view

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
        val depth = target.depthTextureView ?: return
        val currentTargets = ensureTargets(color.getWidth(0), color.getHeight(0))
        val skyState = mc.gameRenderer.gameRenderState().levelRenderState.skyRenderState
        val hasSkyLight = mc.level?.dimensionType()?.hasSkyLight() ?: true
        val currentFrameIndex = frameIndex
        val skylight = if (hasSkyLight) Skylight.forFrame(currentFrameIndex, skyState.sunAngle) else Skylight.NO_SKYLIGHT
        HardwareGiverTakerGi.pollExposure()
        LuminaExposure.update()
        if (Lumina.mcDlssLoaded) {
            DLSSIntegration.updateExposure(LuminaExposure.currentExposure)
            DLSSIntegration.updateTonemapOperator(LuminaConfig.tonemapOperator.ordinal)
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLIT).use {
            LuminaFrameProfiler.gpu(LuminaFrameProfiler.Zone.GPU_BLIT).use { blitSceneColor(color, depth, currentTargets) }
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
        val noisy = currentTargets.noisyColor.view
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val materialAtlas = PbrMaterialAtlases.textureView
        // Shared TLAS is prepared once, then consumed only by giver/taker GI.
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL).use {
            HardwareRayAcceleration.prepare(hwRayScene, cameraPosition.x, cameraPosition.y, cameraPosition.z)
        }
        // Use the origin of the committed TLAS, including when a busy FIF slot defers a shift.
        val anchor = HardwareRayAcceleration.worldAnchor()
        if (anchor == null) {
            HardwareRaySupport.lastGiverTakerHardware = false
            compositeToMain(color, currentTargets.sceneColor.view)
            return
        }
        scratchHwCameraOffset.set(
            (cameraPosition.x - anchor.blockX).toFloat(),
            (cameraPosition.y - anchor.blockY).toFloat(),
            (cameraPosition.z - anchor.blockZ).toFloat(),
        )
        // Debug geometry is already in the captured scene; GI would only overwrite it.
        if (mc.debugEntries.isCurrentlyEnabled(Lumina.BLAS_TLAS_DEBUG)) {
            HardwareRaySupport.lastGiverTakerHardware = false
            compositeToMain(color, currentTargets.sceneColor.view)
            return
        }
        val giUsed = if (materialAtlas != null) {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI).use {
                HardwareGiverTakerGi.render(
                    GiverTakerFrame(
                        albedo = currentTargets.primaryMaterial.view,
                        normal = currentTargets.normalRoughness.view,
                        position = currentTargets.surfacePosition.view,
                        specularAlbedo = currentTargets.specularAlbedo.view,
                        primaryMaterial = currentTargets.primaryMaterial.view,
                        primaryOptical = currentTargets.primaryOptical.view,
                        geometricNormal = currentTargets.geometricNormal.view,
                        materialAtlas = materialAtlas,
                        blockAtlas = blockAtlas,
                        sceneColor = currentTargets.sceneColor.view,
                        sceneDepth = depth,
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
                    )
                )
            }
        } else false
        HardwareRaySupport.lastGiverTakerHardware = giUsed
        // A failed dispatch leaves noisyColor from an older frame. Keep vanilla/SR instead.
        if (!giUsed) {
            compositeToMain(color, currentTargets.sceneColor.view)
            return
        }

        val resetDlss = consumeHistoryReset()
        val directGuides = (HardwareGiverTakerGi.lastDirectGuides as? me.snowmii.dlss.api.RayReconstructionGuides)?.copy(resetHistory = resetDlss)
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
        HardwareGiverTakerGi.resetReference()
        pendingHistoryReset.set(true)
    }

    internal fun consumeHistoryReset(): Boolean = pendingHistoryReset.getAndSet(false)

    fun markBlockChanged(
        level: net.minecraft.world.level.BlockGetter, pos: net.minecraft.core.BlockPos,
        previous: net.minecraft.world.level.block.state.BlockState, current: net.minecraft.world.level.block.state.BlockState,
    ) {
        if (!LuminaConfig.enabled) return
        hwRayScene.markBlockChanged(pos)
        if (previous.block != current.block || previous.fluidState != current.fluidState ||
            net.minecraft.world.phys.shapes.Shapes.joinIsNotEmpty(previous.getShape(level, pos), current.getShape(level, pos),
                net.minecraft.world.phys.shapes.BooleanOp.NOT_SAME)
        ) HardwareGiverTakerGi.markBlockChanged(pos)
    }

    fun markSectionUncompiled(sectionKey: Long) {
        hwRayScene.markUncompiled(sectionKey)
    }

    fun markSectionCaptureStarted(sectionPos: SectionPos, sourceRevision: Long) {
        if (LuminaConfig.enabled && hwRayScene.wantsSection(sectionPos)) {
            hwRayScene.markCaptureStarted(sectionPos.asLong(), sourceRevision)
        }
    }

    fun wantsSectionCapture(sectionPos: SectionPos): Boolean = LuminaConfig.enabled && hwRayScene.wantsSection(sectionPos)


    fun captureSection(
        sectionPos: SectionPos,
        region: RenderSectionRegion,
        results: SectionCompiler.Results,
        canonical: CanonicalCapture = CanonicalCapture.EMPTY,
    ) {
        if (!LuminaConfig.enabled || !hwRayScene.wantsSection(sectionPos)) return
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
            HardwareGiverTakerGi.releaseWorldResources()
        } else {
            clearTargets()
        }
        HardwareRayAcceleration.invalidateForLevelChange(worldLeaving = newLevel == null)
    }

    fun clearTargets() {
        val t = targets ?: return
        val clear = Vector4f(0f, 0f, 0f, 0f)
        val encoder = RenderSystem.getDevice().createCommandEncoder()
        encoder.clearColorTexture(t.noisyColor.texture, clear)
        encoder.clearColorTexture(t.specularAlbedo.texture, clear)
        encoder.clearColorTexture(t.normalRoughness.texture, clear)
        encoder.clearColorTexture(t.surfacePosition.texture, clear)
        encoder.clearColorTexture(t.primaryMaterial.texture, clear)
        encoder.clearColorTexture(t.primaryOptical.texture, clear)
        encoder.clearColorTexture(t.geometricNormal.texture, clear)
        encoder.clearColorTexture(t.sceneColor.texture, clear)
        encoder.clearColorTexture(t.skyColor.texture, clear)
    }

    fun waitForRenderPearl() {
        val device = runCatching { RenderSystem.getDevice() }.getOrNull() ?: return
        val encoder = runCatching { device.createCommandEncoder() }.getOrNull() ?: return
        check((encoder as? FrontendCommandEncoder)?.isInRenderPass != true) {
            "Cannot drain RenderPearl during a render pass"
        }
        // An idle device does not rotate RenderPearl's deferred destruction queue.
        val submits = if (VulkanContextRegistry.getCurrent() != null)
            VulkanCommandEncoder.MAX_SUBMITS_IN_FLIGHT else 1
        repeat(submits) { encoder.submit() }
        waitForGpuIdle()
    }

    fun waitForGpuIdle() {
        HardwareRayAcceleration.waitForDeviceIdle()
    }

    fun attachNormalTarget(descriptor: RenderPassDescriptor): RenderPassDescriptor {
        if (!LuminaConfig.enabled || PbrMaterialAtlases.textureView == null) return descriptor
        val label = descriptor.label().get()
        if (label != "Main" && label != "Solid") return descriptor
        // Preserve foreign MRT layouts. mc-dlss object-velocity passes use separate labels.
        val existingAttachments = descriptor.colorAttachments()
        if (existingAttachments.size != 1) return descriptor
        val first = existingAttachments[0] ?: return descriptor
        val color = first.textureView()
        PbrMaterialAtlases.updateSettings(
            LuminaConfig.transparentIor.toFloat(),
            LuminaConfig.dynamicGeometryTracing,
            rasterMipBias(
                LuminaConfig.mipBias,
                Lumina.mcDlssLoaded && DLSSIntegration.isUpscalingActive(),
                color.getWidth(0), Minecraft.getInstance().window.width,
            ),
        )
        val currentTargets = ensureTargets(color.getWidth(0), color.getHeight(0))

        val attachments = ArrayList<RenderPassDescriptor.Attachment<Optional<Vector4fc>>>(7)
        attachments += first
        attachments += RenderPassDescriptor.Attachment(currentTargets.normalRoughness.view, clearNormalRoughness)
        attachments += RenderPassDescriptor.Attachment(currentTargets.surfacePosition.view, clearZeroVec4)
        attachments += RenderPassDescriptor.Attachment(currentTargets.specularAlbedo.view, clearZeroVec4)
        attachments += RenderPassDescriptor.Attachment(currentTargets.primaryMaterial.view, clearZeroVec4)
        attachments += RenderPassDescriptor.Attachment(currentTargets.primaryOptical.view, clearZeroVec4)
        attachments += RenderPassDescriptor.Attachment(currentTargets.geometricNormal.view, clearZeroVec4)
        return RenderPassDescriptor(
            descriptor.label(), attachments, descriptor.depthAttachment(), descriptor.renderArea()
        )
    }

    fun isNormalPass(attachments: List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>>): Boolean =
        attachments.any { it.textureView() === targets?.normalRoughness?.view }

    fun bindMaterialAtlases(pass: RenderPass) {
        val materials = PbrMaterialAtlases.textureView ?: return
        // terrain_surface.glsl uses explicit textureLod to match Minecraft's RGSS footprint.
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true)
        pass.setUniform("LuminaMaterials", materials, sampler)
        pass.setUniform("LuminaMaterialSettings", checkNotNull(PbrMaterialAtlases.settingsBuffer))
    }

    fun rememberPipeline(compiled: CompiledRenderPipeline, source: RenderPipeline) {
        sourcePipelines[compiled] = source
        if (compiled is FrontendRenderPipeline) {
            sourcePipelinesByName[compiled.name()] = source
        }
    }

    fun normalPipeline(compiled: CompiledRenderPipeline): CompiledRenderPipeline {
        val source = sourcePipelines[compiled]
            ?: (compiled as? FrontendRenderPipeline)?.name()?.let(sourcePipelinesByName::get)
            ?: return compiled
        if (source.colorTargetStates.size != 1) return compiled
        val pipeline = normalPipelines.getOrPut(source) { source.withNormalTarget() }
        return RenderSystem.getCompiledPipeline(pipeline)
    }

    private fun RenderPipeline.withNormalTarget(): RenderPipeline {
        val isTranslucentParticle = location.path.contains("translucent_particle")
        val baseTarget = colorTargetStates[0]
        val firstTarget = if (isTranslucentParticle && baseTarget != null) {
            ColorTargetState(Optional.empty(), baseTarget.format, ColorTargetState.WRITE_ALL)
        } else {
            baseTarget
        }
        val targets = arrayOf(
            firstTarget,
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.R16_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
        )
        val snippet = RenderPipeline.Snippet(
            shaders,
            Optional.of(shaderDefines),
            Optional.of(bindGroupLayouts + Pipelines.MATERIAL_SAMPLERS),
            targets,
            targets.size,
            Optional.ofNullable(depthStencilState),
            Optional.of(polygonMode),
            Optional.of(isCull),
            vertexFormatBindings.toTypedArray(),
            Optional.of(primitiveTopology),
            pushConstantSize()
        )
        val builder = RenderPipeline.builder(snippet)
            .withLocation(Lumina.id("pipeline/normal/${location.namespace}/${location.path}"))
            .withShaderDefine("LUMINA_NORMALS")
        if (location.path.contains("translucent_terrain") || location.path.contains("translucent_block")) {
            builder.withShaderDefine("LUMINA_TRANSLUCENT_LAYER")
        }
        if (isTranslucentParticle) {
            builder.withShaderDefine("LUMINA_TRANSLUCENT_PARTICLE")
        }
        me.snowmii.lumina.compat.TerrainBackend.forVertexShader(shaders[ShaderType.VERTEX])?.configure(builder)
        return builder.build()
    }

    private fun blitSceneColor(color: GpuTextureView, depth: GpuTextureView, currentTargets: RenderTargets) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina scene-color preservation" }, currentTargets.sceneColor.view, Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(Pipelines.SURFACE))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", color, sampler)
            it.setUniform("SkyTexture", currentTargets.skyColor.view, sampler)
            it.setUniform("DepthTexture", depth, sampler)
            it.setUniform("LuminaExposureSettings", LuminaExposure.buffer())
            it.draw(3, 1, 0, 0)
        }
    }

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

    private fun ensureTargets(newWidth: Int, newHeight: Int): RenderTargets {
        val existing = targets
        if (newWidth == width && newHeight == height && existing != null) return existing
        closeTargets()
        width = newWidth
        height = newHeight
        val newTargets = RenderTargets(
            noisyColor = Target("NoisyColor", GpuFormat.RGBA16_FLOAT, width, height),
            specularAlbedo = Target("PrimaryEmission", GpuFormat.R16_FLOAT, width, height),
            normalRoughness = Target("NormalRoughness", GpuFormat.RGBA16_FLOAT, width, height),
            sceneColor = Target("SceneColor", GpuFormat.RGBA16_FLOAT, width, height),
            skyColor = Target("SkyColor", GpuFormat.RGBA16_FLOAT, width, height),
            surfacePosition = Target("SurfacePosition", GpuFormat.RGBA32_FLOAT, width, height),
            primaryMaterial = Target("PrimaryMaterial", GpuFormat.RGBA16_FLOAT, width, height),
            primaryOptical = Target("PrimaryOptical", GpuFormat.RGBA16_FLOAT, width, height),
            geometricNormal = Target("GeometricNormal", GpuFormat.RGBA16_FLOAT, width, height),
        )
        val clear = Vector4f(0f, 0f, 0f, 0f)
        RenderSystem.getDevice().createCommandEncoder().apply {
            clearColorTexture(newTargets.specularAlbedo.texture, clear)
            clearColorTexture(newTargets.skyColor.texture, clear)
        }
        Lumina.guides = null
        targets = newTargets
        return newTargets
    }

    private fun closeTargets() {
        targets?.close()
        targets = null
    }
}

private class RenderTargets(
    val noisyColor: Target,
    val specularAlbedo: Target,
    val normalRoughness: Target,
    val sceneColor: Target,
    val skyColor: Target,
    val surfacePosition: Target,
    val primaryMaterial: Target,
    val primaryOptical: Target,
    val geometricNormal: Target,
) : AutoCloseable {
    override fun close() {
        noisyColor.close()
        specularAlbedo.close()
        normalRoughness.close()
        sceneColor.close()
        skyColor.close()
        surfacePosition.close()
        primaryMaterial.close()
        primaryOptical.close()
        geometricNormal.close()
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

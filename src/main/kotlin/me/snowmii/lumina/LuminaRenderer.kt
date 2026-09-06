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
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import me.snowmii.lumina.engine.accel.HardwareRayScene
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.captureSectionMeshes
import me.snowmii.lumina.engine.gi.GiverTakerFrame
import me.snowmii.lumina.engine.gi.HardwareGiverTakerGi
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import me.snowmii.lumina.mixin.LevelExtractorAccesor
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.util.ARGB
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
    private var frameIndex = 0
    private val sourcePipelines = IdentityHashMap<CompiledRenderPipeline, RenderPipeline>()
    private val sourcePipelinesByName = HashMap<String, RenderPipeline>()
    private val normalPipelines = IdentityHashMap<RenderPipeline, RenderPipeline>()
    private val levelProjectionMatrix = Matrix4f()
    private var projectionCaptured = false

    private val pendingHistoryReset = java.util.concurrent.atomic.AtomicBoolean(false)

    // Allocation-free scratch members for per-frame render passes
    private val clearColor = Vector4f(0f, 0f, 0f, 0f)
    private val scratchViewToWorld = Matrix4f()
    private val scratchBaseProjection = Matrix4f()
    private val scratchHwCameraOffset = Vector3f()
    private val scratchSkyColor = Vector3f()
    private val scratchViewEyeOffset = Vector3f()
    private val scratchInvMat = Matrix4f()

    fun beginWorldFrame() {
        projectionCaptured = false
    }

    fun captureProjection(projectionMatrix: Matrix4f) {
        if (projectionCaptured) return
        levelProjectionMatrix.set(projectionMatrix)
        projectionCaptured = true
    }

    fun render() {
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.LUMINA).use { renderProfiled() }
    }

    private fun renderProfiled() {
        Lumina.guides = null
        val target = mc.gameRenderer.mainRenderTarget()
        val color = target.colorTextureView ?: return
        val depth = target.depthTextureView ?: return
        val currentTargets = ensureTargets(color.getWidth(0), color.getHeight(0))
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLIT).use {
            blitSceneColor(color, currentTargets)
            val encoder = RenderSystem.getDevice().createCommandEncoder()
            encoder.clearColorTexture(currentTargets.specularHitDistance.texture, clearColor)
        }

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD).use { hwRayScene.upload() }
        HardwareRayAcceleration.beginFrame()

        val skyState = ((mc.levelExtractor) as LevelExtractorAccesor).levelRenderState.skyRenderState
        val argb = skyState.skyColor
        if (argb != 0) {
            scratchSkyColor.set(
                ARGB.red(argb) / 255.0f,
                ARGB.green(argb) / 255.0f,
                ARGB.blue(argb) / 255.0f,
            )
        } else {
            scratchSkyColor.set(0.45f, 0.65f, 1.0f)
        }
        mc.gameRenderer.mainCamera().getViewRotationMatrix(scratchViewToWorld).invert()
        scratchBaseProjection.set(mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.projectionMatrix)
        effectiveEyeInView(scratchBaseProjection, levelProjectionMatrix, scratchViewEyeOffset, scratchInvMat)
        val cameraPosition = mc.gameRenderer.mainCamera().position()
        val camSecX = SectionPos.blockToSectionCoord(kotlin.math.floor(cameraPosition.x).toInt())
        val camSecY = SectionPos.blockToSectionCoord(kotlin.math.floor(cameraPosition.y).toInt())
        val camSecZ = SectionPos.blockToSectionCoord(kotlin.math.floor(cameraPosition.z).toInt())
        val originX = SectionPos.sectionToBlockCoord(camSecX)
        val originY = SectionPos.sectionToBlockCoord(camSecY)
        val originZ = SectionPos.sectionToBlockCoord(camSecZ)
        val hwRayOrigin = net.minecraft.core.BlockPos(originX, originY, originZ)
        scratchHwCameraOffset.set(
            (cameraPosition.x - originX).toFloat(),
            (cameraPosition.y - originY).toFloat(),
            (cameraPosition.z - originZ).toFloat(),
        )
        val currentFrameIndex = frameIndex++
        val skylight = Skylight.forFrame(currentFrameIndex, skyState.sunAngle)
        val noisy = currentTargets.noisyColor.view
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val materialNormalAo = PbrMaterialAtlases.normalAoView
        val materialSpecularRoughness = PbrMaterialAtlases.specularRoughnessView
        val materialProperties = PbrMaterialAtlases.propertiesView
        // Shared TLAS is prepared once, then consumed only by giver/taker GI.
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL).use {
            HardwareRayAcceleration.prepare(hwRayScene, hwRayOrigin)
        }
        val giUsed = if (
            materialNormalAo != null && materialSpecularRoughness != null && materialProperties != null
        ) {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.GI).use {
                HardwareGiverTakerGi.render(
                    GiverTakerFrame(
                        hwScene = hwRayScene,
                        albedo = currentTargets.diffuseAlbedo.view,
                        normal = currentTargets.normalRoughness.view,
                        position = currentTargets.surfacePosition.view,
                        specularAlbedo = currentTargets.specularAlbedo.view,
                        primaryMaterial = currentTargets.primaryMaterial.view,
                        primaryOptical = currentTargets.primaryOptical.view,
                        geometricNormal = currentTargets.geometricNormal.view,
                        materialNormalAo = materialNormalAo,
                        materialSpecularRoughness = materialSpecularRoughness,
                        materialProperties = materialProperties,
                        blockAtlas = blockAtlas,
                        sceneColor = currentTargets.sceneColor.view,
                        sceneDepth = depth,
                        output = noisy,
                        hitDistanceOutput = currentTargets.specularHitDistance.view,
                        width = width,
                        height = height,
                        viewToWorld = scratchViewToWorld,
                        projection = levelProjectionMatrix,
                        currentSectionX = camSecX,
                        currentSectionY = camSecY,
                        currentSectionZ = camSecZ,
                        cameraOffset = scratchHwCameraOffset,
                        viewEyeOffset = scratchViewEyeOffset,
                        skyColor = scratchSkyColor,
                        skylight = skylight,
                        frameIndex = currentFrameIndex,
                        takerMaxBounces = LuminaConfig.takerMaxBounces,
                        giverEnabled = LuminaConfig.giverEnabled,
                        giverMaxBounces = LuminaConfig.giverMaxBounces,
                        hollowGlass = LuminaConfig.hollowGlass,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        accelMaxDistance = LuminaConfig.accelBlockRadius.toFloat(),
                        sunSkylightThreshold = LuminaConfig.sunSkylightThreshold,
                    )
                )
            }
        } else false
        HardwareRaySupport.lastGiverTakerHardware = giUsed
        // A failed dispatch leaves noisyColor from an older frame. Keep vanilla/SR instead.
        if (!giUsed) return

        val resetDlss = consumeHistoryReset()
        val guideFrame = GuideFrame(
            width = width,
            height = height,
            noisyColor = noisy,
            diffuseAlbedo = currentTargets.diffuseAlbedo.view,
            specularAlbedo = currentTargets.specularAlbedo.view,
            normalRoughness = currentTargets.normalRoughness.view,
            specularHitDistance = currentTargets.specularHitDistance.view,
            resetHistory = resetDlss,
        )
        // Minecraft emits debug gizmos before this post-process. Terrain coverage would replace
        // their pixels, so debug mode keeps the original scene and disables RR guide consumption.
        if (mc.debugEntries.isCurrentlyEnabled(Lumina.BLAS_TLAS_DEBUG)) {
            Lumina.guides = null
            return
        }
        Lumina.guides = guideFrame
        val compositePreview = !Lumina.mcDlssLoaded || DLSSIntegration.shouldCompositePreview(guideFrame)
        if (compositePreview) {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.COMPOSITE).use { compositeToMain(color, noisy, currentTargets) }
        }
    }

    fun requestHistoryReset() {
        pendingHistoryReset.set(true)
    }

    internal fun consumeHistoryReset(): Boolean = pendingHistoryReset.getAndSet(false)

    // Routine remeshing must not discard whole-screen RR accumulation.
    fun markSectionUncompiled(sectionKey: Long) {
        hwRayScene.markUncompiled(sectionKey)
    }

    fun markSectionCaptureStarted(sectionPos: SectionPos, sourceRevision: Long) {
        if (LuminaConfig.enabled && hwRayScene.wantsSection(sectionPos)) {
            hwRayScene.markCaptureStarted(sectionPos.asLong(), sourceRevision)
        }
    }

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
        hwRayScene.capture(sectionPos, captureSectionMeshes(region, sectionPos.origin(), results, effectiveCanonical))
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

    fun waitForGpuIdle() {
        HardwareRayAcceleration.waitForDeviceIdle()
    }

    fun attachNormalTarget(descriptor: RenderPassDescriptor): RenderPassDescriptor {
        if (!LuminaConfig.enabled) return descriptor
        val label = descriptor.label().get()
        if (label != "Main" && label != "Solid") return descriptor
        // Preserve foreign MRT layouts. mc-dlss object-velocity passes use separate labels.
        val existingAttachments = descriptor.colorAttachments().filterNotNull()
        if (existingAttachments.size != 1) return descriptor
        val color = existingAttachments[0].textureView()
        val currentTargets = ensureTargets(color.getWidth(0), color.getHeight(0))

        val attachments = ArrayList(existingAttachments)
        attachments += RenderPassDescriptor.Attachment(currentTargets.normalRoughness.view, Optional.of<Vector4fc>(Vector4f(0f, 0f, 1f, 1f)))
        attachments += RenderPassDescriptor.Attachment(currentTargets.surfacePosition.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(currentTargets.diffuseAlbedo.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(currentTargets.specularAlbedo.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(currentTargets.primaryMaterial.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(currentTargets.primaryOptical.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(currentTargets.geometricNormal.view, Optional.of<Vector4fc>(Vector4f()))
        return RenderPassDescriptor(
            descriptor.label(), attachments, descriptor.depthAttachment(), descriptor.renderArea()
        )
    }

    fun isNormalPass(attachments: List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>>): Boolean =
        attachments.any { it.textureView() === targets?.normalRoughness?.view }

    fun bindMaterialAtlases(pass: RenderPass) {
        val normalAo = PbrMaterialAtlases.normalAoView ?: return
        val specularRoughness = PbrMaterialAtlases.specularRoughnessView ?: return
        val properties = PbrMaterialAtlases.propertiesView ?: return
        // terrain_surface.glsl uses explicit textureLod to match Minecraft's RGSS footprint.
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true)
        pass.setUniform("LuminaNormalAo", normalAo, sampler)
        pass.setUniform("LuminaSpecularRoughness", specularRoughness, sampler)
        pass.setUniform("LuminaMaterialProperties", properties, sampler)
    }

    fun rememberPipeline(compiled: CompiledRenderPipeline, source: RenderPipeline) {
        sourcePipelines[compiled] = source
        if (compiled is FrontendRenderPipeline) {
            sourcePipelinesByName[compiled.name()] = source
        }
    }

    private var cachedHollowGlass = LuminaConfig.hollowGlass

    fun normalPipeline(compiled: CompiledRenderPipeline): CompiledRenderPipeline {
        val source = sourcePipelines[compiled]
            ?: (compiled as? FrontendRenderPipeline)?.name()?.let(sourcePipelinesByName::get)
            ?: return compiled
        if (source.colorTargetStates.size != 1) return compiled
        if (cachedHollowGlass != LuminaConfig.hollowGlass) {
            cachedHollowGlass = LuminaConfig.hollowGlass
            normalPipelines.clear()
        }
        val pipeline = normalPipelines.getOrPut(source) { source.withNormalTarget() }
        return RenderSystem.getCompiledPipeline(pipeline)
    }

    private fun RenderPipeline.withNormalTarget(): RenderPipeline {
        val targets = arrayOf(
            colorTargetStates[0],
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.RGBA32_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL),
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
        val hollowSuffix = if (LuminaConfig.hollowGlass) "/hollow" else "/solid"
        val builder = RenderPipeline.builder(snippet)
            .withLocation(Lumina.id("pipeline/normal/${location.namespace}/${location.path}$hollowSuffix"))
            .withShaderDefine("LUMINA_NORMALS")
        if (location.path.contains("translucent_terrain") || location.path.contains("translucent_block")) {
            builder.withShaderDefine("LUMINA_TRANSLUCENT_LAYER")
            if (LuminaConfig.hollowGlass) {
                builder.withShaderDefine("LUMINA_HOLLOW_GLASS")
            }
        }
        if (shaders[ShaderType.VERTEX]?.path == "core/terrain") {
            builder
                .withVertexShader(Lumina.id("core/terrain"))
                .withFragmentShader(Lumina.id("core/terrain"))
        }
        return builder.build()
    }

    private fun blitSceneColor(color: GpuTextureView, currentTargets: RenderTargets) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina scene-color preservation" }, currentTargets.sceneColor.view, Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(Pipelines.SURFACE))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", color, sampler)
            it.draw(3, 1, 0, 0)
        }
    }

    private fun compositeToMain(color: GpuTextureView, noisy: GpuTextureView, currentTargets: RenderTargets) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina guide preview" }, color, Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(Pipelines.PREVIEW))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", noisy, sampler)
            it.setUniform("SceneTexture", currentTargets.sceneColor.view, sampler)
            it.setUniform("DiffuseTexture", currentTargets.diffuseAlbedo.view, sampler)
            it.setUniform("SpecularTexture", currentTargets.specularAlbedo.view, sampler)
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
            diffuseAlbedo = Target("DiffuseAlbedo", GpuFormat.RGBA16_FLOAT, width, height),
            specularAlbedo = Target("SpecularAlbedo", GpuFormat.RGBA16_FLOAT, width, height),
            normalRoughness = Target("NormalRoughness", GpuFormat.RGBA16_FLOAT, width, height),
            specularHitDistance = Target("SpecularHitDistance", GpuFormat.RGBA16_FLOAT, width, height),
            sceneColor = Target("SceneColor", GpuFormat.RGBA16_FLOAT, width, height),
            surfacePosition = Target("SurfacePosition", GpuFormat.RGBA32_FLOAT, width, height),
            primaryMaterial = Target("PrimaryMaterial", GpuFormat.RGBA16_FLOAT, width, height),
            primaryOptical = Target("PrimaryOptical", GpuFormat.RGBA16_FLOAT, width, height),
            geometricNormal = Target("GeometricNormal", GpuFormat.RGBA16_FLOAT, width, height),
        )
        val clear = Vector4f(0f, 0f, 0f, 0f)
        RenderSystem.getDevice().createCommandEncoder().apply {
            clearColorTexture(newTargets.specularAlbedo.texture, clear)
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
    val diffuseAlbedo: Target,
    val specularAlbedo: Target,
    val normalRoughness: Target,
    val specularHitDistance: Target,
    val sceneColor: Target,
    val surfacePosition: Target,
    val primaryMaterial: Target,
    val primaryOptical: Target,
    val geometricNormal: Target,
) : AutoCloseable {
    override fun close() {
        noisyColor.close()
        diffuseAlbedo.close()
        specularAlbedo.close()
        normalRoughness.close()
        specularHitDistance.close()
        sceneColor.close()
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

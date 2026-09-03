package me.snowmii.lumina

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import com.mojang.renderpearl.api.pipeline.*
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import me.snowmii.lumina.engine.*
import me.snowmii.lumina.material.PbrMaterialAtlases
import me.snowmii.lumina.mixin.LevelExtractorAccesor
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import net.minecraft.data.AtlasIds
import net.minecraft.util.ARGB
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import org.joml.Vector4fc
import java.util.*

internal fun effectiveEyeInView(baseProjection: Matrix4f, renderedProjection: Matrix4f): Vector3f =
    Matrix4f(baseProjection).invert().mul(renderedProjection).invert().transformPosition(Vector3f())

class LuminaRenderer {
    private val mc get() = Minecraft.getInstance()
    private val hwRayScene = HardwareRayScene()
    private var width = 0
    private var height = 0
    // --- RR-standard guides (used for lighting with or without RR) ---
    private var noisyColor: Target? = null
    private var diffuseAlbedo: Target? = null
    /** Placeholder until Lumina has a specular path; also supplied as RR hit-distance. */
    private var specularAlbedo: Target? = null
    private var normalRoughness: Target? = null
    private var specularHitDistance: Target? = null
    // --- Lumina-only (not RR guide slots) ---
    private var sceneColor: Target? = null
    private var surfacePosition: Target? = null
    /** Unlit linear base color + canonical diffuse weight for primary BSDF evaluation. */
    private var primaryMaterial: Target? = null
    private var primaryOptical: Target? = null
    private var frameIndex = 0
    private val sourcePipelines = IdentityHashMap<CompiledRenderPipeline, RenderPipeline>()
    private val sourcePipelinesByName = HashMap<String, RenderPipeline>()
    private val normalPipelines = IdentityHashMap<RenderPipeline, RenderPipeline>()
    private val levelProjectionMatrix = Matrix4f()
    private var projectionCaptured = false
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
        val target = mc.gameRenderer.mainRenderTarget()
        val color = target.colorTextureView ?: return
        val depth = target.depthTextureView ?: return
        ensureTargets(color.getWidth(0), color.getHeight(0))
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLIT).use {
            blitSceneColor(color)
            val encoder = RenderSystem.getDevice().createCommandEncoder()
            val clear = Vector4f(0f, 0f, 0f, 0f)
            encoder.clearColorTexture(noisyColor!!.texture, clear)
            encoder.clearColorTexture(specularHitDistance!!.texture, clear)
        }

        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.UPLOAD).use { hwRayScene.upload() }
        HardwareRayAcceleration.beginFrame()

        val skyState = ((mc.levelExtractor) as LevelExtractorAccesor).levelRenderState.skyRenderState
        val skyColorVec = ARGB.vector4fFromARGB32(skyState.skyColor)
        val skyColor = Vector3f(skyColorVec.x, skyColorVec.y, skyColorVec.z)
        val viewToWorld = mc.gameRenderer.mainCamera().getViewRotationMatrix(Matrix4f()).invert()
        val baseProjection = Matrix4f(mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.projectionMatrix)
        val viewEyeOffset = effectiveEyeInView(baseProjection, levelProjectionMatrix)
        val cameraPosition = mc.gameRenderer.mainCamera().position()
        val cameraSection = SectionPos.of(
            SectionPos.blockToSectionCoord(kotlin.math.floor(cameraPosition.x).toInt()),
            SectionPos.blockToSectionCoord(kotlin.math.floor(cameraPosition.y).toInt()),
            SectionPos.blockToSectionCoord(kotlin.math.floor(cameraPosition.z).toInt()),
        )
        val hwRayOrigin = cameraSection.origin()
        val hwCameraOffset = Vector3f(
            (cameraPosition.x - hwRayOrigin.x).toFloat(),
            (cameraPosition.y - hwRayOrigin.y).toFloat(),
            (cameraPosition.z - hwRayOrigin.z).toFloat(),
        )
        val currentFrameIndex = frameIndex++
        val skylight = Skylight.forFrame(currentFrameIndex, skyState.sunAngle)
        val noisy = noisyColor!!.view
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
                    albedo = diffuseAlbedo!!.view,
                    normal = normalRoughness!!.view,
                    position = surfacePosition!!.view,
                    depth = depth,
                    specularAlbedo = specularAlbedo!!.view,
                    primaryMaterial = primaryMaterial!!.view,
                    primaryOptical = primaryOptical!!.view,
                    materialNormalAo = materialNormalAo,
                    materialSpecularRoughness = materialSpecularRoughness,
                    materialProperties = materialProperties,
                    blockAtlas = blockAtlas,
                    output = noisy,
                    width = width,
                    height = height,
                    viewToWorld = viewToWorld,
                    projection = levelProjectionMatrix,
                    currentSectionX = cameraSection.x(),
                    currentSectionY = cameraSection.y(),
                    currentSectionZ = cameraSection.z(),
                    cameraOffset = hwCameraOffset,
                    viewEyeOffset = viewEyeOffset,
                    skyColor = skyColor,
                    skylight = skylight,
                    frameIndex = currentFrameIndex,
                    takerMaxBounces = LuminaConfig.takerMaxBounces,
                    giverEnabled = LuminaConfig.giverEnabled,
                    giverSourcesPerFrame = LuminaConfig.giverSourcesPerFrame,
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

        val guideFrame = LuminaGuideFrame(
            width = width,
            height = height,
            noisyColor = noisy,
            diffuseAlbedo = diffuseAlbedo!!.view,
            specularAlbedo = specularAlbedo!!.view,
            normalRoughness = normalRoughness!!.view,
            specularHitDistance = specularHitDistance!!.view,
        )
        // Minecraft emits debug gizmos before this post-process. Terrain coverage would replace
        // their pixels, so debug mode keeps the original scene and disables RR guide consumption.
        if (mc.debugEntries.isCurrentlyEnabled(Lumina.BLAS_TLAS_DEBUG)) {
            Lumina.guides = null
            return
        }
        Lumina.guides = guideFrame
        val compositePreview = !Lumina.mcDlssLoaded || McDlssIntegration.shouldCompositePreview(guideFrame)
        if (compositePreview) {
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.COMPOSITE).use { compositeToMain(color, noisy) }
        }
    }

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
        ensureTargets(color.getWidth(0), color.getHeight(0))

        val attachments = ArrayList(existingAttachments)
        attachments += RenderPassDescriptor.Attachment(normalRoughness!!.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(surfacePosition!!.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(diffuseAlbedo!!.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(specularAlbedo!!.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(primaryMaterial!!.view, Optional.of<Vector4fc>(Vector4f()))
        attachments += RenderPassDescriptor.Attachment(primaryOptical!!.view, Optional.of<Vector4fc>(Vector4f()))
        return RenderPassDescriptor(
            descriptor.label(), attachments, descriptor.depthAttachment(), descriptor.renderArea()
        )
    }

    fun isNormalPass(attachments: List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>>): Boolean =
        attachments.any { it.textureView() === normalRoughness?.view }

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

    fun normalPipeline(compiled: CompiledRenderPipeline): CompiledRenderPipeline {
        val source = sourcePipelines[compiled]
            ?: (compiled as? FrontendRenderPipeline)?.name()?.let(sourcePipelinesByName::get)
            ?: return compiled
        if (source.colorTargetStates.size != 1) return compiled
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
        )
        val snippet = RenderPipeline.Snippet(
            shaders,
            Optional.of(shaderDefines),
            Optional.of(bindGroupLayouts + LuminaPipeline.MATERIAL_SAMPLERS),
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
        if (shaders[ShaderType.VERTEX]?.path == "core/terrain") {
            builder
                .withVertexShader(Lumina.id("core/terrain"))
                .withFragmentShader(Lumina.id("core/terrain"))
        }
        return builder.build()
    }

    private fun blitSceneColor(color: GpuTextureView) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina scene-color preservation" }, sceneColor!!.view, Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.SURFACE))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", color, sampler)
            it.draw(3, 1, 0, 0)
        }
    }

    private fun compositeToMain(color: GpuTextureView, noisy: GpuTextureView) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina guide preview" }, color, java.util.Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.PREVIEW))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", noisy, sampler)
            it.setUniform("SceneTexture", sceneColor!!.view, sampler)
            it.setUniform("DiffuseTexture", diffuseAlbedo!!.view, sampler)
            it.setUniform("SpecularTexture", specularAlbedo!!.view, sampler)
            it.draw(3, 1, 0, 0)
        }
    }

    private fun ensureTargets(newWidth: Int, newHeight: Int) {
        if (newWidth == width && newHeight == height) return
        closeTargets()
        width = newWidth
        height = newHeight
        // RR-standard set
        noisyColor = Target("NoisyColor", GpuFormat.RGBA16_FLOAT, width, height)
        diffuseAlbedo = Target("DiffuseAlbedo", GpuFormat.RGBA16_FLOAT, width, height)
        specularAlbedo = Target("SpecularAlbedo", GpuFormat.RGBA16_FLOAT, width, height)
        normalRoughness = Target("NormalRoughness", GpuFormat.RGBA16_FLOAT, width, height)
        specularHitDistance = Target("SpecularHitDistance", GpuFormat.RGBA16_FLOAT, width, height)
        // Lumina-only
        sceneColor = Target("SceneColor", GpuFormat.RGBA16_FLOAT, width, height)
        surfacePosition = Target("SurfacePosition", GpuFormat.RGBA32_FLOAT, width, height)
        primaryMaterial = Target("PrimaryMaterial", GpuFormat.RGBA16_FLOAT, width, height)
        primaryOptical = Target("PrimaryOptical", GpuFormat.RGBA16_FLOAT, width, height)
        val clear = Vector4f(0f, 0f, 0f, 0f)
        RenderSystem.getDevice().createCommandEncoder().apply {
            clearColorTexture(specularAlbedo!!.texture, clear)
        }
        Lumina.guides = null
    }

    private fun closeTargets() {
        noisyColor?.close()
        diffuseAlbedo?.close()
        specularAlbedo?.close()
        normalRoughness?.close()
        specularHitDistance?.close()
        sceneColor?.close()
        surfacePosition?.close()
        primaryMaterial?.close()
        primaryOptical?.close()
        noisyColor = null
        diffuseAlbedo = null
        specularAlbedo = null
        normalRoughness = null
        specularHitDistance = null
        sceneColor = null
        surfacePosition = null
        primaryMaterial = null
        primaryOptical = null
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

/** Lighting targets consumed by optional DLSS ray reconstruction. */
data class LuminaGuideFrame(
    val width: Int,
    val height: Int,
    val noisyColor: GpuTextureView,
    val diffuseAlbedo: GpuTextureView,
    val specularAlbedo: GpuTextureView,
    val normalRoughness: GpuTextureView,
    val specularHitDistance: GpuTextureView,
)

object LuminaPipeline {
    private val inputs = BindGroupLayout.builder()
        .withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .build()
    private val previewInputs = BindGroupLayout.builder()
        .withUniform("ColorTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("SceneTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("DiffuseTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("SpecularTexture", UniformType.COMBINED_IMAGE_SAMPLER)
        .build()
    private val floatColor = ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL)

    val MATERIAL_SAMPLERS: BindGroupLayout = BindGroupLayout.builder()
        .withUniform("LuminaNormalAo", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaSpecularRoughness", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LuminaMaterialProperties", UniformType.COMBINED_IMAGE_SAMPLER)
        .build()
    val SURFACE: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(Lumina.id("pipeline/pt_surface"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("pt_surface"))
            .withBindGroupLayout(inputs)
            .withColorTargetState(0, floatColor)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build()
    )
    val PREVIEW: RenderPipeline = RenderPipelines.register(
        RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(Lumina.id("pipeline/pt_preview"))
            .withVertexShader("core/screenquad")
            .withFragmentShader(Lumina.id("pt_preview"))
            .withBindGroupLayout(previewInputs)
            .withColorTargetState(0, ColorTargetState.DEFAULT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build()
    )
}

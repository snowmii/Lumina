package me.snowmii.lumina
import me.snowmii.lumina.engine.*

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.ShaderType
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.material.PbrMaterialAtlases
import me.snowmii.lumina.mixin.LevelExtractorAccesor
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.data.AtlasIds
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.util.ARGB
import net.minecraft.util.Mth
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import org.joml.Vector4fc
import org.lwjgl.system.MemoryStack
import java.util.IdentityHashMap
import java.util.Optional

private const val PT_SETTINGS_SIZE = 128

internal fun effectiveEyeInView(baseProjection: Matrix4f, renderedProjection: Matrix4f): Vector3f =
    Matrix4f(baseProjection).invert().mul(renderedProjection).invert().transformPosition(Vector3f())

class LuminaRenderer {
    private val mc get() = Minecraft.getInstance()
    private val rayScene = RayScene()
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
    /** HW emissive / ambient intermediate before additive combine into [noisyColor]. */
    private var lightingScratch: Target? = null
    private var frameIndex = 0
    private val sourcePipelines = IdentityHashMap<CompiledRenderPipeline, RenderPipeline>()
    private val sourcePipelinesByName = HashMap<String, RenderPipeline>()
    private val normalPipelines = IdentityHashMap<RenderPipeline, RenderPipeline>()
    private val levelProjectionMatrix = Matrix4f()
    private var projectionCaptured = false
    private val ptSettings by lazy {
        RenderSystem.getDevice().createBuffer(
            { "Lumina path-tracing settings" },
            GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST,
            PT_SETTINGS_SIZE.toLong()
        )
    }

    fun beginWorldFrame() {
        projectionCaptured = false
    }

    fun captureProjection(projectionMatrix: Matrix4f) {
        if (projectionCaptured) return
        levelProjectionMatrix.set(projectionMatrix)
        projectionCaptured = true
    }

    fun render() {
        val target = mc.gameRenderer.mainRenderTarget()
        val color = target.colorTextureView ?: return
        val depth = target.depthTextureView ?: return
        ensureTargets(color.getWidth(0), color.getHeight(0))
        blitSceneColor(color)

        val encoder = RenderSystem.getDevice().createCommandEncoder()
        val clear = Vector4f(0f, 0f, 0f, 0f)
        encoder.clearColorTexture(noisyColor!!.texture, clear)
        encoder.clearColorTexture(lightingScratch!!.texture, clear)
        encoder.clearColorTexture(specularHitDistance!!.texture, clear)

        val softwareRays = Lumina.wantsSoftwareRays()
        if (softwareRays) rayScene.upload()
        if (Lumina.wantsHardwareRays()) {
            hwRayScene.upload()
            HardwareRayTracer.beginFrame()
        }

        val skyState = ((mc.levelExtractor) as LevelExtractorAccesor).levelRenderState.skyRenderState
        val sunAngle = skyState.sunAngle
        val sunHeight = Mth.cos(sunAngle.toDouble())
        val sunHorizontal = -Mth.sin(sunAngle.toDouble())
        val sunAzimuth = Math.toRadians(LuminaConfig.sunAzimuthOffsetDegrees)
        val sunDirection = Vector3f(
            sunHorizontal * Mth.cos(sunAzimuth),
            sunHeight,
            sunHorizontal * Mth.sin(sunAzimuth)
        )
        val skyColorVec = ARGB.vector4fFromARGB32(skyState.skyColor)
        val skyColor = Vector3f(skyColorVec.x, skyColorVec.y, skyColorVec.z)
        val viewToWorld = mc.gameRenderer.mainCamera().getViewRotationMatrix(Matrix4f()).invert()
        val baseProjection = Matrix4f(mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.projectionMatrix)
        val viewEyeOffset = effectiveEyeInView(baseProjection, levelProjectionMatrix)
        val cameraPosition = mc.gameRenderer.mainCamera().position()
        val cameraBlockPosition = BlockPos.containing(cameraPosition)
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
        // PtSettings is read only by the software DDA shaders.
        if (softwareRays) MemoryStack.stackPush().use {
            val settings = Std140Builder.onStack(it, PT_SETTINGS_SIZE)
                .putVec4(
                    sunDirection.x,
                    sunDirection.y,
                    sunDirection.z,
                    maxOf(sunHeight, 0.0f) * LuminaConfig.sunIntensityMultiplier.toFloat()
                )
                .putMat4f(viewToWorld)
                .putIVec4(
                    cameraBlockPosition.x,
                    cameraBlockPosition.y,
                    cameraBlockPosition.z,
                    LuminaConfig.lightReguess.coerceIn(0, 8),
                )
                .putVec4(
                    (cameraPosition.x - cameraBlockPosition.x).toFloat(),
                    (cameraPosition.y - cameraBlockPosition.y).toFloat(),
                    (cameraPosition.z - cameraBlockPosition.z).toFloat(),
                    LuminaConfig.blockLightIntensityMultiplier.toFloat()
                )
                .putIVec4(
                    rayScene.emissiveCount,
                    currentFrameIndex,
                    rayScene.trianglePageHeight,
                    LuminaConfig.raysPerPixel.coerceIn(1, 16),
                )
                .get()
            encoder.writeToBuffer(ptSettings.slice(), settings)
        }

        val noisy = noisyColor!!.view
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val materialNormalAo = PbrMaterialAtlases.normalAoView
        val materialSpecularRoughness = PbrMaterialAtlases.specularRoughnessView
        val materialProperties = PbrMaterialAtlases.propertiesView
        val cameraOffset = Vector3f(
            (cameraPosition.x - cameraBlockPosition.x).toFloat(),
            (cameraPosition.y - cameraBlockPosition.y).toFloat(),
            (cameraPosition.z - cameraBlockPosition.z).toFloat(),
        )
        // HW TLAS + rayQuery use section-origin space (rebuild TLAS once per 16-block section).
        if (Lumina.wantsHardwareRays()) {
            HardwareRayTracer.prepareSceneAcceleration(hwRayScene, hwRayOrigin)
        }

        HardwareRaySupport.lastSunHardware = false
        when (LuminaConfig.sunRayMode) {
            RayPassMode.OFF -> Unit
            RayPassMode.HARDWARE -> {
                val sunHardware = if (
                    materialNormalAo != null && materialSpecularRoughness != null && materialProperties != null
                ) HardwareRayTracer.traceSunVisibility(
                    SunRayFrame(
                        albedo = diffuseAlbedo!!.view,
                        normal = normalRoughness!!.view,
                        position = surfacePosition!!.view,
                        depth = depth,
                        output = noisy,
                        blockAtlas = blockAtlas,
                        specularAlbedo = specularAlbedo!!.view,
                        primaryMaterial = primaryMaterial!!.view,
                        materialNormalAo = materialNormalAo,
                        materialSpecularRoughness = materialSpecularRoughness,
                        materialProperties = materialProperties,
                        width = width,
                        height = height,
                        sunDirection = sunDirection,
                        sunIntensity = maxOf(sunHeight, 0.0f) * LuminaConfig.sunIntensityMultiplier.toFloat(),
                        viewToWorld = viewToWorld,
                        projection = levelProjectionMatrix,
                        cameraBlockPosition = hwRayOrigin,
                        cameraOffset = hwCameraOffset,
                        viewEyeOffset = viewEyeOffset,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        frameIndex = currentFrameIndex,
                        maxBounces = LuminaConfig.sunMaxBounces.coerceIn(1, 8),
                    )
                ) else false
                // No software fallback: an unavailable TLAS leaves this pass unlit for the frame.
                HardwareRaySupport.lastSunHardware = sunHardware
            }
            RayPassMode.SOFTWARE -> renderSunRay(noisy, depth, blockAtlas)
        }

        HardwareRaySupport.lastEmissiveHardware = false
        when (LuminaConfig.emissiveRayMode) {
            RayPassMode.OFF -> Unit
            RayPassMode.HARDWARE -> {
                val hardwareEmissive = if (materialProperties != null) HardwareRayTracer.traceEmissive(
                    EmissiveRayFrame(
                        hwScene = hwRayScene,
                        albedo = diffuseAlbedo!!.view,
                        normal = normalRoughness!!.view,
                        position = surfacePosition!!.view,
                        depth = depth,
                        output = lightingScratch!!.view,
                        blockAtlas = blockAtlas,
                        materialProperties = materialProperties,
                        width = width,
                        height = height,
                        viewToWorld = viewToWorld,
                        projection = levelProjectionMatrix,
                        cameraBlockPosition = hwRayOrigin,
                        cameraOffset = hwCameraOffset,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        emissiveCount = hwRayScene.emissiveCount,
                        frameIndex = currentFrameIndex,
                        raysPerPixel = LuminaConfig.raysPerPixel.coerceIn(1, 16),
                    )
                ) else false
                HardwareRaySupport.lastEmissiveHardware = hardwareEmissive
                if (hardwareEmissive) renderEmissiveCombine(noisy, lightingScratch!!.view)
            }
            RayPassMode.SOFTWARE -> renderEmissiveRay(noisy, depth, blockAtlas)
        }

        HardwareRaySupport.lastAmbientHardware = false
        when (LuminaConfig.ambientRayMode) {
            RayPassMode.OFF -> Unit
            RayPassMode.HARDWARE -> {
                // Ambient is hardware-only (all-triangle TLAS).
                // Debug colors must replace noisyColor — additive combine turns blue glass into
                // magenta (blue+red) / cyan (blue+lantern) and hides the real classification.
                val ambientDebug = HardwareRayTracer.ambientDebugActive()
                val hardwareAmbient = if (
                    materialNormalAo != null && materialSpecularRoughness != null && materialProperties != null
                ) HardwareRayTracer.traceAmbient(
                    AmbientRayFrame(
                        hwScene = hwRayScene,
                        albedo = diffuseAlbedo!!.view,
                        normal = normalRoughness!!.view,
                        position = surfacePosition!!.view,
                        depth = depth,
                        output = if (ambientDebug) noisy else lightingScratch!!.view,
                        blockAtlas = blockAtlas,
                        specularAlbedo = specularAlbedo!!.view,
                        primaryMaterial = primaryMaterial!!.view,
                        materialNormalAo = materialNormalAo,
                        materialSpecularRoughness = materialSpecularRoughness,
                        materialProperties = materialProperties,
                        width = width,
                        height = height,
                        viewToWorld = viewToWorld,
                        projection = levelProjectionMatrix,
                        cameraBlockPosition = hwRayOrigin,
                        cameraOffset = hwCameraOffset,
                        viewEyeOffset = viewEyeOffset,
                        blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat(),
                        frameIndex = currentFrameIndex,
                        raysPerPixel = LuminaConfig.raysPerPixel.coerceIn(1, 16),
                        maxBlocks = LuminaConfig.accelBlockRadius,
                        maxBounces = LuminaConfig.ambientMaxBounces.coerceIn(1, 8),
                        skyColor = skyColor,
                    )
                ) else false
                HardwareRaySupport.lastAmbientHardware = hardwareAmbient
                if (hardwareAmbient && !ambientDebug) {
                    renderEmissiveCombine(noisy, lightingScratch!!.view)
                }
            }
            RayPassMode.SOFTWARE -> Unit // Legacy config is migrated to HARDWARE.
        }

        if (HardwareRayTracer.ambientNormalDebugActive()) {
            Lumina.guides = null
            blitNormalDebug(color, noisy)
            return
        }

        val guideFrame = LuminaGuideFrame(
            width = width,
            height = height,
            noisyColor = noisy,
            diffuseAlbedo = diffuseAlbedo!!.view,
            specularAlbedo = specularAlbedo!!.view,
            normalRoughness = normalRoughness!!.view,
            specularHitDistance = specularHitDistance!!.view,
        )
        Lumina.guides = guideFrame
        if (!Lumina.mcDlssLoaded || McDlssIntegration.shouldCompositePreview(guideFrame)) {
            compositeToMain(color, noisy)
        }
    }

    fun captureSection(sectionPos: SectionPos, region: RenderSectionRegion, results: SectionCompiler.Results) {
        val wantsSoftware = Lumina.wantsSoftwareRays() && rayScene.wantsSection(sectionPos)
        val wantsHardware = Lumina.wantsHardwareRays() && hwRayScene.wantsSection(sectionPos)
        if (!wantsSoftware && !wantsHardware) return
        // One block scan and quad walk feeds both scenes; each repacks for its own consumer.
        val capture = captureSectionMeshes(region, sectionPos.origin(), results)
        if (wantsSoftware) rayScene.capture(sectionPos, capture)
        if (wantsHardware) hwRayScene.capture(sectionPos, capture)
    }

    fun refreshAccelRadius() {
        hwRayScene.refreshAccelRadius()
    }

    /** A pass switched mode; repopulate whichever scene was idle and has no captures. */
    fun refreshRayModes() {
        if (Lumina.wantsSoftwareRays()) rayScene.refreshKeepRange()
        if (Lumina.wantsHardwareRays()) hwRayScene.refreshAccelRadius()
    }

    fun attachNormalTarget(descriptor: RenderPassDescriptor): RenderPassDescriptor {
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
        if (shaders[ShaderType.VERTEX]?.path == "core/terrain") {
            builder
                .withVertexShader(Lumina.id("core/terrain"))
                .withFragmentShader(Lumina.id("core/terrain"))
        }
        return builder.build()
    }

	private fun renderSunRay(color: GpuTextureView, depth: GpuTextureView, blockAtlas: GpuTextureView) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)

        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina sunlight" }, color, java.util.Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.SUN_RAY))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("AlbedoTexture", diffuseAlbedo!!.view, sampler)
            it.setUniform("NormalTexture", normalRoughness!!.view, sampler)
			it.setUniform("DepthTexture", depth, sampler)
			it.setUniform("BlockAtlas", blockAtlas, sampler)
            it.setUniform("PtSettings", ptSettings)
            rayScene.bind(it)
            it.draw(3, 1, 0, 0)
        }
    }

	private fun renderEmissiveRay(noisy: GpuTextureView, depth: GpuTextureView, blockAtlas: GpuTextureView) {
        if (rayScene.emissiveCount <= 0) return
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)

        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina emissive lights" }, noisy, java.util.Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.EMISSIVE_RAY))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("AlbedoTexture", diffuseAlbedo!!.view, sampler)
            it.setUniform("NormalTexture", normalRoughness!!.view, sampler)
            it.setUniform("DepthTexture", depth, sampler)
            it.setUniform("BlockAtlas", blockAtlas, sampler)
            it.setUniform("PtSettings", ptSettings)
            rayScene.bind(it)
            rayScene.bindEmissives(it)
            it.draw(3, 1, 0, 0)
        }
    }


	private fun renderEmissiveCombine(noisy: GpuTextureView, emissive: GpuTextureView) {
		val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
		RenderSystem.getDevice().createCommandEncoder().createRenderPass(
			{ "Lumina emissive combine" }, noisy, java.util.Optional.empty()
		).use {
			it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.EMISSIVE_COMBINE))
			RenderSystem.bindDefaultUniforms(it)
			it.setUniform("EmissiveHistory", emissive, sampler)
			it.draw(3, 1, 0, 0)
		}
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

    private fun blitNormalDebug(color: GpuTextureView, normalDebug: GpuTextureView) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina mapped-normal debug" }, color, Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.NORMAL_DEBUG))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", normalDebug, sampler)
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
        lightingScratch = Target("LightingScratch", GpuFormat.RGBA16_FLOAT, width, height)
        val clear = Vector4f(0f, 0f, 0f, 0f)
        RenderSystem.getDevice().createCommandEncoder().apply {
            clearColorTexture(specularAlbedo!!.texture, clear)
            clearColorTexture(lightingScratch!!.texture, clear)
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
        lightingScratch?.close()
        noisyColor = null
        diffuseAlbedo = null
        specularAlbedo = null
        normalRoughness = null
        specularHitDistance = null
        sceneColor = null
        surfacePosition = null
        primaryMaterial = null
        lightingScratch = null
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

package me.snowmii.lumina

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.frontend.FrontendRenderPipeline
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.dlss.api.RayReconstruction
import me.snowmii.dlss.api.RayReconstructionGuides
import me.snowmii.dlss.api.rayReconstructionGuidesOf
import me.snowmii.dlss.client.ClientRuntime
import me.snowmii.lumina.mixin.LevelExtractorAccesor
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.data.AtlasIds
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import org.joml.Vector4fc
import org.lwjgl.system.MemoryStack
import java.util.IdentityHashMap
import java.util.Optional

private const val PT_SETTINGS_SIZE = 144

class LuminaRenderer {
    private val mc get() = Minecraft.getInstance()
    private val rayScene = RayScene()
    private var width = 0
    private var height = 0
    private var diffuseAlbedo: Target? = null
    private var specularAlbedo: Target? = null
    private var normalRoughness: Target? = null
    private var noisyColor: Target? = null
    private var specularHitDistance: Target? = null
    private var emissiveHistoryA: Target? = null
    private var emissiveHistoryB: Target? = null
    private var ambientScratch: Target? = null
    private var emissiveHistoryWriteA = true
    private var frameIndex = 0
    private val sourcePipelines = IdentityHashMap<CompiledRenderPipeline, RenderPipeline>()
    private val sourcePipelinesByName = HashMap<String, RenderPipeline>()
    private val normalPipelines = IdentityHashMap<RenderPipeline, RenderPipeline>()
    private val levelProjectionMatrix = Matrix4f()
    private val ptSettings by lazy {
        RenderSystem.getDevice().createBuffer(
            { "Lumina path-tracing settings" },
            GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST,
            PT_SETTINGS_SIZE.toLong()
        )
    }

    fun captureProjection(projectionMatrix: Matrix4f) {
        levelProjectionMatrix.set(projectionMatrix)
    }

    fun render() {
        val target = mc.gameRenderer.mainRenderTarget()
        val color = target.colorTextureView ?: return
        val depth = target.depthTextureView ?: return
        ensureTargets(color.getWidth(0), color.getHeight(0))
        Lumina.disableDlssForAccumulation()

        val encoder = RenderSystem.getDevice().createCommandEncoder()
        encoder.clearColorTexture(specularAlbedo!!.texture, Vector4f(0f, 0f, 0f, 0f))
        encoder.clearColorTexture(specularHitDistance!!.texture, Vector4f(0f, 0f, 0f, 0f))

        encoder.createRenderPass(
            RenderPassDescriptor.builder { "Lumina diffuse albedo" }
                .withColorAttachment(diffuseAlbedo!!.view)
                .build()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.SURFACE))
            RenderSystem.bindDefaultUniforms(it)
            val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
            it.setUniform("ColorTexture", color, sampler)
            it.draw(3, 1, 0, 0)
        }

        rayScene.upload()
		HardwareRayTracer.beginFrame()

        val sunAngle = ((mc.levelExtractor) as LevelExtractorAccesor).levelRenderState.skyRenderState.sunAngle
        val sunHeight = Mth.cos(sunAngle.toDouble())
        val sunHorizontal = -Mth.sin(sunAngle.toDouble())
        val sunAzimuth = Math.toRadians(Lumina.sunAzimuthOffsetDegrees)
        val sunDirection = Vector3f(
            sunHorizontal * Mth.cos(sunAzimuth),
            sunHeight,
            sunHorizontal * Mth.sin(sunAzimuth)
        )
        val viewToWorld = mc.gameRenderer.mainCamera().getViewRotationMatrix(Matrix4f()).invert()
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
        MemoryStack.stackPush().use {
            val settings = Std140Builder.onStack(it, PT_SETTINGS_SIZE)
                .putVec4(
                    sunDirection.x,
                    sunDirection.y,
                    sunDirection.z,
                    maxOf(sunHeight, 0.0f) * Lumina.sunIntensityMultiplier.toFloat()
                )
                .putMat4f(viewToWorld)
                .putIVec4(
                    cameraBlockPosition.x,
                    cameraBlockPosition.y,
                    cameraBlockPosition.z,
                    Lumina.lightReguess.coerceIn(0, 8),
                )
                .putVec4(
                    (cameraPosition.x - cameraBlockPosition.x).toFloat(),
                    (cameraPosition.y - cameraBlockPosition.y).toFloat(),
                    (cameraPosition.z - cameraBlockPosition.z).toFloat(),
                    Lumina.blockLightIntensityMultiplier.toFloat()
                )
                .putIVec4(
                    rayScene.emissiveCount,
                    currentFrameIndex,
                    rayScene.trianglePageHeight,
                    Lumina.raysPerPixel.coerceIn(1, 16),
                )
                .putIVec4(Lumina.ambientMaxBlocks.coerceIn(1, 256), 0, 0, 0)
                .get()
            encoder.writeToBuffer(ptSettings.slice(), settings)
        }

        val noisy = noisyColor!!.view
        val blockAtlas = mc.atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS).textureView
        val cameraOffset = Vector3f(
            (cameraPosition.x - cameraBlockPosition.x).toFloat(),
            (cameraPosition.y - cameraBlockPosition.y).toFloat(),
            (cameraPosition.z - cameraBlockPosition.z).toFloat(),
        )
        // HW TLAS + rayQuery use section-origin space (rebuild TLAS once per 16-block section).
        if (Lumina.wantsHardwareRays()) {
            HardwareRayTracer.prepareSceneAcceleration(rayScene, hwRayOrigin)
        }

        HardwareRaySupport.lastSunHardware = false
        when (Lumina.sunRayMode) {
            RayPassMode.OFF -> blitAlbedo(noisy)
            RayPassMode.HARDWARE -> {
                val sunHardware = HardwareRayTracer.traceSunVisibility(
                    SunRayFrame(
                        rayScene = rayScene,
                        albedo = diffuseAlbedo!!.view,
                        normal = normalRoughness!!.view,
                        depth = depth,
                        output = noisy,
                        blockAtlas = blockAtlas,
                        width = width,
                        height = height,
                        sunDirection = sunDirection,
                        sunIntensity = maxOf(sunHeight, 0.0f) * Lumina.sunIntensityMultiplier.toFloat(),
                        viewToWorld = viewToWorld,
                        projection = levelProjectionMatrix,
                        cameraBlockPosition = hwRayOrigin,
                        cameraOffset = hwCameraOffset,
                        blockLightIntensity = Lumina.blockLightIntensityMultiplier.toFloat(),
                    )
                )
                HardwareRaySupport.lastSunHardware = sunHardware
                if (!sunHardware) renderSunRay(noisy, depth, blockAtlas)
            }
            RayPassMode.SOFTWARE -> renderSunRay(noisy, depth, blockAtlas)
        }

        HardwareRaySupport.lastEmissiveHardware = false
        when (Lumina.emissiveRayMode) {
            RayPassMode.OFF -> Unit
            RayPassMode.HARDWARE -> {
                if (Lumina.temporalAccumulation) {
                    renderEmissiveAccumulate(noisy, depth, blockAtlas)
                } else {
                    val hardwareEmissive = HardwareRayTracer.traceEmissive(
                        EmissiveRayFrame(
                            rayScene = rayScene,
                            albedo = diffuseAlbedo!!.view,
                            normal = normalRoughness!!.view,
                            depth = depth,
                            output = emissiveHistoryA!!.view,
                            blockAtlas = blockAtlas,
                            width = width,
                            height = height,
                            viewToWorld = viewToWorld,
                            projection = levelProjectionMatrix,
                            cameraBlockPosition = hwRayOrigin,
                            cameraOffset = hwCameraOffset,
                            blockLightIntensity = Lumina.blockLightIntensityMultiplier.toFloat(),
                            emissiveCount = rayScene.emissiveCount,
                            frameIndex = currentFrameIndex,
                            raysPerPixel = Lumina.raysPerPixel.coerceIn(1, 16),
                        )
                    )
                    HardwareRaySupport.lastEmissiveHardware = hardwareEmissive
                    if (hardwareEmissive) {
                        renderEmissiveCombine(noisy, emissiveHistoryA!!.view)
                    } else {
                        renderEmissiveRay(noisy, depth, blockAtlas)
                    }
                }
            }
            RayPassMode.SOFTWARE -> {
                if (Lumina.temporalAccumulation) {
                    renderEmissiveAccumulate(noisy, depth, blockAtlas)
                } else {
                    renderEmissiveRay(noisy, depth, blockAtlas)
                }
            }
        }

        HardwareRaySupport.lastAmbientHardware = false
        when (Lumina.ambientRayMode) {
            RayPassMode.OFF -> Unit
            RayPassMode.HARDWARE -> {
                // Ambient is hardware-only (all-triangle TLAS).
                val hardwareAmbient = HardwareRayTracer.traceAmbient(
                    AmbientRayFrame(
                        rayScene = rayScene,
                        albedo = diffuseAlbedo!!.view,
                        normal = normalRoughness!!.view,
                        depth = depth,
                        output = ambientScratch!!.view,
                        blockAtlas = blockAtlas,
                        width = width,
                        height = height,
                        viewToWorld = viewToWorld,
                        projection = levelProjectionMatrix,
                        cameraBlockPosition = hwRayOrigin,
                        cameraOffset = hwCameraOffset,
                        blockLightIntensity = Lumina.blockLightIntensityMultiplier.toFloat(),
                        frameIndex = currentFrameIndex,
                        raysPerPixel = Lumina.raysPerPixel.coerceIn(1, 16),
                        maxBlocks = minOf(
                            Lumina.ambientMaxBlocks.coerceIn(1, 256),
                            Lumina.hwAccelSectionRadius.coerceIn(1, 16) * 16,
                        ),
                    )
                )
                HardwareRaySupport.lastAmbientHardware = hardwareAmbient
                if (hardwareAmbient) {
                    renderEmissiveCombine(noisy, ambientScratch!!.view)
                }
            }
            RayPassMode.SOFTWARE -> Unit // Legacy config is migrated to HARDWARE.
        }

        val guideFrame = LuminaGuideFrame(
            width = width,
            height = height,
            diffuseAlbedo = diffuseAlbedo!!.view,
            specularAlbedo = specularAlbedo!!.view,
            normalRoughness = normalRoughness!!.view,
            noisyColor = noisy,
            specularHitDistance = specularHitDistance!!.view,
        )
        Lumina.guides = guideFrame
        val rrGuides = if (Lumina.mcDlssLoaded) {
            rayReconstructionGuidesOf(
                guideFrame.noisyColor,
                guideFrame.diffuseAlbedo,
                guideFrame.specularAlbedo,
                guideFrame.normalRoughness,
                guideFrame.specularHitDistance,
            )
        } else {
            null
        }
        if (shouldCompositePreview(rrGuides)) {
            compositeToMain(color)
        }
    }

    fun captureSection(sectionPos: SectionPos, region: RenderSectionRegion, results: SectionCompiler.Results) {
        rayScene.capture(sectionPos, region, results)
    }

    fun refreshAccelRadius() {
        rayScene.refreshAccelRadius()
    }

    fun attachNormalTarget(descriptor: RenderPassDescriptor): RenderPassDescriptor {
        val label = descriptor.label().get()
        if (label != "Main" && label != "Solid") return descriptor
        val color = descriptor.colorAttachments().firstOrNull()?.textureView() ?: return descriptor
        ensureTargets(color.getWidth(0), color.getHeight(0))

        val attachments = ArrayList(descriptor.colorAttachments().filterNotNull())
        attachments += RenderPassDescriptor.Attachment(normalRoughness!!.view, Optional.of<Vector4fc>(Vector4f()))
        return RenderPassDescriptor(
            descriptor.label(), attachments, descriptor.depthAttachment(), descriptor.renderArea()
        )
    }

    fun isNormalPass(attachments: List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>>): Boolean =
        attachments.any { it.textureView() === normalRoughness?.view }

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
            ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL)
        )
        val snippet = RenderPipeline.Snippet(
            shaders,
            Optional.of(shaderDefines),
            Optional.of(bindGroupLayouts),
            targets,
            targets.size,
            Optional.ofNullable(depthStencilState),
            Optional.of(polygonMode),
            Optional.of(isCull),
            vertexFormatBindings.toTypedArray(),
            Optional.of(primitiveTopology),
            pushConstantSize()
        )
        return RenderPipeline.builder(snippet)
            .withLocation(Lumina.id("pipeline/normal/${location.namespace}/${location.path}"))
            .withShaderDefine("LUMINA_NORMALS")
            .build()
    }

	private fun blitAlbedo(noisy: GpuTextureView) {
		val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
		RenderSystem.getDevice().createCommandEncoder().createRenderPass(
			{ "Lumina albedo blit" }, noisy, java.util.Optional.empty()
		).use {
			it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.SURFACE))
			RenderSystem.bindDefaultUniforms(it)
			it.setUniform("ColorTexture", diffuseAlbedo!!.view, sampler)
			it.draw(3, 1, 0, 0)
		}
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

    private fun renderEmissiveAccumulate(noisy: GpuTextureView, depth: GpuTextureView, blockAtlas: GpuTextureView) {
        val historyRead = if (emissiveHistoryWriteA) emissiveHistoryB!! else emissiveHistoryA!!
        val historyWrite = if (emissiveHistoryWriteA) emissiveHistoryA!! else emissiveHistoryB!!
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)

        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina emissive accumulate" }, historyWrite.view, java.util.Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.EMISSIVE_ACCUMULATE))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("AlbedoTexture", diffuseAlbedo!!.view, sampler)
            it.setUniform("NormalTexture", normalRoughness!!.view, sampler)
            it.setUniform("DepthTexture", depth, sampler)
            it.setUniform("BlockAtlas", blockAtlas, sampler)
            it.setUniform("EmissiveHistory", historyRead.view, sampler)
            it.setUniform("PtSettings", ptSettings)
            rayScene.bind(it)
            rayScene.bindEmissives(it)
            it.draw(3, 1, 0, 0)
        }

		renderEmissiveCombine(noisy, historyWrite.view)
		emissiveHistoryWriteA = !emissiveHistoryWriteA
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

    private fun shouldCompositePreview(rrGuides: RayReconstructionGuides?): Boolean {
        if (Lumina.temporalAccumulation) return true
        if (!Lumina.mcDlssLoaded) return true
        if (!RayReconstruction.enabled) return true
        // Runtime-off still runs BeforeDlssEvaluation, but mc-dlss no longer evaluates RR guides.
        val controls = ClientRuntime.active().activeControls()
        if (controls == null || !controls.enabled) return true
        // Guides missing or RR inactive this frame: composite so rays stay visible under SR/vanilla.
        if (rrGuides == null) return true
        // RR armed with valid guides during the DLSS world phase: mc-dlss reads noisyColor directly.
        return ClientRuntime.active().activeWorldPhase() == null
    }

    private fun compositeToMain(color: GpuTextureView) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { "Lumina guide preview" }, color, java.util.Optional.empty()
        ).use {
            it.setPipeline(RenderSystem.getCompiledPipeline(LuminaPipeline.PREVIEW))
            RenderSystem.bindDefaultUniforms(it)
            it.setUniform("ColorTexture", noisyColor!!.view, sampler)
            it.draw(3, 1, 0, 0)
        }
    }

    private fun ensureTargets(newWidth: Int, newHeight: Int) {
        if (newWidth == width && newHeight == height) return
        closeTargets()
        width = newWidth
        height = newHeight
        diffuseAlbedo = Target("DiffuseAlbedo", GpuFormat.RGBA16_FLOAT, width, height)
        specularAlbedo = Target("SpecularAlbedo", GpuFormat.RGBA16_FLOAT, width, height)
        normalRoughness = Target("NormalRoughness", GpuFormat.RGBA16_FLOAT, width, height)
        noisyColor = Target("NoisyColor", GpuFormat.RGBA16_FLOAT, width, height)
        specularHitDistance = Target("SpecularHitDistance", GpuFormat.RGBA16_FLOAT, width, height)
        emissiveHistoryA = Target("EmissiveHistoryA", GpuFormat.RGBA16_FLOAT, width, height)
        emissiveHistoryB = Target("EmissiveHistoryB", GpuFormat.RGBA16_FLOAT, width, height)
        ambientScratch = Target("AmbientScratch", GpuFormat.RGBA16_FLOAT, width, height)
        emissiveHistoryWriteA = true
        val clear = Vector4f(0f, 0f, 0f, 0f)
        RenderSystem.getDevice().createCommandEncoder().apply {
            clearColorTexture(emissiveHistoryA!!.texture, clear)
            clearColorTexture(emissiveHistoryB!!.texture, clear)
            clearColorTexture(ambientScratch!!.texture, clear)
        }
        Lumina.guides = null
    }

    private fun closeTargets() {
        diffuseAlbedo?.close()
        specularAlbedo?.close()
        normalRoughness?.close()
        noisyColor?.close()
        specularHitDistance?.close()
        emissiveHistoryA?.close()
        emissiveHistoryB?.close()
        ambientScratch?.close()
        diffuseAlbedo = null
        specularAlbedo = null
        normalRoughness = null
        noisyColor = null
        specularHitDistance = null
        emissiveHistoryA = null
        emissiveHistoryB = null
        ambientScratch = null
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

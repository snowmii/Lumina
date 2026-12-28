package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.TextureMaterials
import me.snowmii.lumina.mixin.accessor.RenderTypeAccessor
import me.snowmii.lumina.mixin.level.TracedLevelRenderer
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.terrain.MovingBlockQuads
import me.snowmii.lumina.session.LuminaRenderState
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.BindlessTextureRegistry
import net.fabricmc.fabric.api.client.renderer.v1.mesh.Mesh
import net.fabricmc.fabric.api.client.renderer.v1.render.submit.ExtendedBlockModelSubmit
import net.fabricmc.fabric.api.client.renderer.v1.sprite.SpriteFinder
import net.fabricmc.fabric.impl.client.indigo.renderer.render.ExtendedBlockModelFeatureRenderer
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.model.Model
import net.minecraft.client.model.`object`.banner.BannerFlagModel
import net.minecraft.client.model.`object`.equipment.ShieldModel
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.OrderedSubmitNodeCollector
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.Sheets
import net.minecraft.client.renderer.SubmitNodeCollector
import net.minecraft.client.renderer.block.BlockModelRenderState
import net.minecraft.client.renderer.block.MovingBlockRenderState
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.blockentity.BeaconRenderer
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.blockentity.state.SignRenderState
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
import net.minecraft.client.renderer.feature.FeatureFrameContext
import net.minecraft.client.renderer.feature.FlameFeatureRenderer
import net.minecraft.client.renderer.feature.LeashFeatureRenderer
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer
import net.minecraft.client.renderer.feature.TextFeatureRenderer
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.rendertype.RenderTypes
import net.minecraft.client.renderer.rendertype.TextureTransform
import net.minecraft.client.renderer.state.OptionsRenderState
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.LevelRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.TickableTexture
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.ModelBakery
import net.minecraft.client.resources.model.geometry.ItemQuads
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import net.minecraft.util.FormattedCharSequence
import net.minecraft.util.Util
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Quaternionf
import org.joml.Vector3f
import org.slf4j.LoggerFactory
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.function.Function

private val RenderType.setup: RenderSetupAccess
    get() = (this as RenderTypeAccessor).`lumina$state`() as RenderSetupAccess

/** Vanilla draws these at full brightness wherever they are: eyes, beams, lightning, energy. */
internal fun RenderType.ignoresWorldLight(useLightmap: Boolean = setup.`lumina$useLightmap`()): Boolean =
    !useLightmap || "EMISSIVE" in pipeline().shaderDefines.flags()

internal class FeatureCapture(private val textures: BindlessTextureRegistry, private val shapes: FeatureShapes) {
    private val mc = Minecraft.getInstance()
    private val sink = FeatureSink()
    private val collector = Collector()
    private val pose = PoseStack()
    private val fallbackPose = PoseStack()
    private var modelMatrices = arrayOfNulls<Matrix4f>(16)
    private var lastModel: Model<*>? = null
    private var lastState: Any? = null
    private var lastVisMask = 0L
    private val lastModelRoot = Matrix4f()
    private var posedCubes = arrayOfNulls<CompiledCube>(32)
    private var posedMatrices = Array(32) { Matrix4f() }
    private var posedCount = 0
    private val quadInstance = QuadInstance()
    private val materials = IdentityHashMap<RenderType, FeatureMaterial>()
    private val materialsBySpec = HashMap<MaterialSpec, FeatureMaterial>()
    private val drawnTexelsByLocation = HashMap<Identifier, CompletableFuture<DrawnTexels?>?>()
    private val failed = HashSet<Class<*>>()
    private val rayOptions = OptionsRenderState().apply { ambientOcclusion = false }
    private val movingQuads = MovingBlockQuads()
    private val textCache = TextShapeCache()
    private var vanillaContext: FeatureFrameContext? = null
    private lateinit var stream: FeatureStream
    private lateinit var vanilla: FeatureFrameContext
    private lateinit var camera: CameraRenderState
    private lateinit var blockSprites: SpriteFinder
    private var ownerLevel = 0
    private var floatingText = false
    private var outlinedText = false
    private var isViewer = false
    private var ownsLight = true
    private var onlyCracks = false
    private var patterned: PatternedSurface? = null
    var lastCaptureCameraDependent = false; private set
    private val blockQuadRadiance: (FloatArray) -> Float = { uvs ->
        val sprite = blockSprites.find((uvs[0] + uvs[4]) / 2f, (uvs[1] + uvs[5]) / 2f)
        Emission.spriteRadiance(sprite, uvs)
    }

    fun beginFrame() {
        textCache.beginFrame()
        val frame = mc.gameRenderer.gameRenderState()
        camera = frame.levelRenderState.cameraRenderState
        blockSprites = (mc.textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS) as TextureAtlas).spriteFinder()
        val cutout = frame.optionsRenderState.cutoutLeaves
        val cached = vanillaContext
        if (cached == null || rayOptions.cutoutLeaves != cutout) {
            rayOptions.cutoutLeaves = cutout
            vanilla = FeatureFrameContext(
                rayOptions, mc.font, mc.modelManager.blockStateModelSet, mc.blockColors, mc.textureManager, mc.atlasManager,
                unusedByGeometry(), unusedByGeometry(),
            ).also { vanillaContext = it }
        } else {
            vanilla = cached
        }
    }

    fun forgetMaterials() {
        materials.clear(); materialsBySpec.clear(); drawnTexelsByLocation.clear()
        shapes.forgetMaterials(); textCache.clear(); vanillaContext = null
    }

    fun forgetTextures(changed: IntArray) {
        var clearText = false
        fun evict(map: MutableMap<*, FeatureMaterial>) {
            val it = map.entries.iterator()
            while (it.hasNext()) {
                val mat = it.next().value
                if (mat === UNTRACED_MATERIAL) continue
                for (idx in changed) if (mat.texture == idx) {
                    if (mat.text) clearText = true
                    it.remove()
                    break
                }
            }
        }
        evict(materials)
        evict(materialsBySpec)
        if (clearText) textCache.clear()
    }

    fun rendererOf(be: BlockEntity): BlockEntityRenderer<BlockEntity, BlockEntityRenderState>? =
        mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(be)
            ?.takeIf { !it.shouldRenderOffScreen() || it is BeaconRenderer<*> }

    /** [breaking] is the stage of the cracks to draw instead of the block itself. */
    fun blockEntity(
        be: BlockEntity, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream, breaking: Int? = null,
    ) {
        if (!be.hasLevel() || !be.type.isValid(be.blockState)) return
        val renderer = rendererOf(be) ?: return
        val kind = if (be is PistonMovingBlockEntity) LightOwner.Kind.BLOCK else LightOwner.Kind.BLOCK_ENTITY
        capture(renderer, stream, kind, be.blockPos.asLong()) {
            sink.litBelow = (checkNotNull(be.level).maxY + 1 - originY).toFloat()
            onlyCracks = breaking != null
            val pos = be.blockPos
            pose.translate((pos.x - originX).toFloat(), (pos.y - originY).toFloat(), (pos.z - originZ).toFloat())
            val state = renderer.createRenderState()
            renderer.extractRenderState(
                be, state, partialTick, camera.pos, breaking?.let { ModelFeatureRenderer.CrumblingOverlay(it, pose.last().copy()) },
            )
            state.lightCoords = 0
            if (state is SignRenderState) state.drawOutline = true
            ownerLevel = be.blockState.lightEmission
            renderer.submit(state, pose, collector, camera)
        }
    }

    fun entity(
        entity: Entity, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream, viewer: Boolean,
    ) {
        val dispatcher = mc.entityRenderDispatcher
        capture(dispatcher.getRenderer(entity), stream, LightOwner.Kind.ENTITY, entity.id.toLong()) {
            if (entity.tickCount == 0) entity.setOldPosAndRot()
            val state = dispatcher.extractEntity(entity, partialTick)
            if (state is TextDisplayEntityRenderState && LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) return@capture
            isViewer = viewer
            dispatcher.submit(state, camera, state.x - originX, state.y - originY, state.z - originZ, pose, collector)
        }
    }

    fun cracks(level: ClientLevel, frame: LevelRenderState, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream) {
        if (frame.blockBreakingRenderStates.isEmpty()) return
        for (breaking in frame.blockBreakingRenderStates) {
            level.getBlockEntity(breaking.blockPos)?.let { blockEntity(it, originX, originY, originZ, partialTick, stream, breaking.progress) }
        }
        val renderer = mc.levelRenderer
        aroundCamera(renderer, originX, originY, originZ, stream) {
            (renderer as TracedLevelRenderer).`lumina$submitBlockDestroyAnimation`(pose, collector, frame)
        }
    }

    fun particles(frame: LevelRenderState, originX: Int, originY: Int, originZ: Int, stream: FeatureStream) {
        for (group in frame.particlesRenderState.particles) {
            aroundCamera(group, originX, originY, originZ, stream) { group.submit(collector, camera) }
        }
    }

    /** Vanilla places these from the camera. They are looked at but light nothing by aim. */
    private inline fun aroundCamera(
        renderer: Any, originX: Int, originY: Int, originZ: Int, stream: FeatureStream, crossinline submit: () -> Unit,
    ) = capture(renderer, stream) {
        ownsLight = false
        sink.origin.set((camera.pos.x - originX).toFloat(), (camera.pos.y - originY).toFloat(), (camera.pos.z - originZ).toFloat())
        submit()
    }

    private fun quadParticles(particles: QuadParticleRenderState) {
        val at = sink.origin
        val access = particles as QuadParticleRenderStateAccess
        for (layer in particles.layers()) {
            val texture = textureIndex(layer.textureAtlasLocation()) ?: continue
            val kind = if (layer.translucent()) TriangleRecord.LAYER_BLENDED else TriangleRecord.LAYER_CUTOUT
            val material = kind or TriangleRecord.packFeatureMaterial(
                texture, TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
            )
            access.`lumina$forEachParticle`(layer) { x, y, z, qx, qy, qz, qw, scale, u0, u1, v0, v1, color, light ->
                if (ARGB.alpha(color) != 0) stream.addParticle(
                    x + at.x, y + at.y, z + at.z, scale, qx, qy, qz, qw, u0, u1, v0, v1, material, ARGB.toABGR(color),
                    TriangleRecord.packEmission(Emission.drawnGlow(light)),
                )
            }
        }
    }

    private inline fun capture(renderer: Any, stream: FeatureStream, kind: LightOwner.Kind, ownerId: Long, crossinline submit: () -> Unit) {
        stream.startOwner(kind, ownerId)
        capture(renderer, stream, submit)
    }

    private inline fun capture(renderer: Any, stream: FeatureStream, crossinline submit: () -> Unit) {
        this.stream = stream
        sink.begin(stream)
        pose.setIdentity()
        ownerLevel = 0; floatingText = false; outlinedText = false; isViewer = false; patterned = null
        ownsLight = true; onlyCracks = false; lastCaptureCameraDependent = false
        lastModel = null; lastState = null; posedCount = 0
        try {
            LuminaRenderState.runWithOwnLightOnly(true) {
                submit()
                flushPatterns()
                sink.finish()
            }
        } catch (failure: Exception) {
            while (!pose.isEmpty) pose.popPose()
            if (failed.add(renderer.javaClass)) logger.warn("Not fully tracing {}: its renderer failed", renderer.javaClass.name, failure)
        }
    }

    private fun select(type: RenderType, light: Int = 0, radiance: Float = 0f, loose: Boolean = false): VertexConsumer =
        select(material(type), light, radiance, loose)

    /** Loose surfaces have no inside to hide. */
    private fun select(material: FeatureMaterial?, light: Int = 0, radiance: Float = 0f, loose: Boolean = false): VertexConsumer {
        if (material == null || (onlyCracks && !material.darkens)) return sink.select(null)
        val own = when {
            !material.unlit -> 0f
            ownerLevel > 0 -> Emission.colouredFaceRadiance(ownerLevel, material.defaultColor)
            else -> Emission.FULLY_LIT_RADIANCE
        }
        return sink.select(
            material, maxOf(radiance, own, Emission.drawnGlow(light)), lightGlows = !floatingText,
            bothSides = loose && material.unculled, givesLight = ownsLight && (!outlinedText || material.raised),
        )
    }

    private data class MaterialSpec(
        val pipeline: RenderPipeline,
        val topology: PrimitiveTopology,
        val location: Identifier?,
        val isOutline: Boolean,
        val hasBlending: Boolean,
        val useLightmap: Boolean,
    )

    private fun RenderPipeline.isPortal() = this === RenderPipelines.END_PORTAL || this === RenderPipelines.END_GATEWAY

    private fun material(type: RenderType): FeatureMaterial? {
        val cached = materials[type]
        if (cached != null) return if (cached === UNTRACED_MATERIAL) null else cached
        val pipeline = type.pipeline()
        val topology = type.primitiveTopology()
        val setup = type.setup
        val location = if (!pipeline.isPortal()) setup.`lumina$textureLocation`(COLOR_TEXTURE) else null
        val useLightmap = setup.`lumina$useLightmap`()
        val spec = MaterialSpec(pipeline, topology, location, type.isOutline, type.hasBlending(), useLightmap)
        val entry = materialsBySpec[spec] ?: (resolve(type, pipeline, topology, location, useLightmap) ?: UNTRACED_MATERIAL).also {
            materialsBySpec[spec] = it
        }
        if (setup.`lumina$textureTransform`() === TextureTransform.DEFAULT_TEXTURING) materials[type] = entry
        return if (entry === UNTRACED_MATERIAL) null else entry
    }

    private fun resolve(
        type: RenderType, pipeline: RenderPipeline, topology: PrimitiveTopology, location: Identifier?, useLightmap: Boolean,
    ): FeatureMaterial? {
        if (type.isOutline || pipeline in UNTRACED || topology !in TRACED_TOPOLOGIES) return null
        val texture = if (location == null) textures.whiteTextureIndex else textureIndex(location) ?: return null
        val darkens = pipeline === RenderPipelines.CRUMBLING
        val unlit = !darkens && type.ignoresWorldLight(useLightmap)
        val pattern = pipeline === RenderPipelines.BANNER_PATTERN
        val layer = when {
            darkens -> TriangleRecord.LAYER_BLENDED
            type.hasBlending() && !pattern -> TriangleRecord.LAYER_TRANSLUCENT
            pattern || pipeline.shaderDefines.values().containsKey(ALPHA_CUTOUT) -> TriangleRecord.LAYER_CUTOUT
            else -> TriangleRecord.LAYER_SOLID
        }
        return FeatureMaterial(
            texture, layer,
            textureFlags = (if (pipeline in GRAYSCALE_TEXT) TerrainLayout.GRAYSCALE_TEXTURE_FLAG else 0) or
                materialFlag(texture),
            topology = topology,
            unlit = unlit,
            unculled = !pipeline.isCull,
            text = pipeline in TEXT || pipeline in GRAYSCALE_TEXT,
            raised = (pipeline.depthStencilState?.depthBiasConstant() ?: 0f) > 0f,
            wrapsV = pipeline in BEAMS,
            darkens = darkens,
            defaultColor = if (pipeline.isPortal()) PORTAL_COLOR else -1,
            glowSheet = location?.takeIf(Emission::sheetGlows),
            drawnTexels = location?.takeIf { unlit }?.let(::drawnTexels),
        )
    }

    private fun drawnTexels(location: Identifier): CompletableFuture<DrawnTexels?>? {
        if (drawnTexelsByLocation.containsKey(location)) return drawnTexelsByLocation[location]
        val file = mc.resourceManager.getResource(location).orElse(null)
        val future = file?.let {
            CompletableFuture.supplyAsync({
                it.open().use(NativeImage::read).use { img ->
                    DrawnTexels(img.width, img.height) { x, y -> ARGB.alpha(img.getPixel(x, y)) != 0 }
                }
            }, Util.backgroundExecutor()).exceptionally { err ->
                logger.warn("Drawing all of {}", location, err)
                null
            }
        }
        drawnTexelsByLocation[location] = future
        return future
    }

    private fun textureIndex(location: Identifier): Int? {
        val texture = mc.textureManager.getTexture(location)
        val view = texture.textureView
        if (view.isClosed) return null
        val animatedSprites = if (texture is TextureAtlas) BlockAtlasIngest.atlasAnimatedBounds(location) else emptyList()
        val dynamic = texture !is TextureAtlas && (texture is TickableTexture || texture is DynamicTexture)
        return if (location in PATTERN_SHEETS) textures.register(view, dynamic = dynamic, animatedSprites = animatedSprites)
        else textures.register(view, TextureMaterials.TEXTURES, dynamic = dynamic, animatedSprites = animatedSprites) {
            TextureMaterials.of(mc.resourceManager, location, texture)
        }
    }

    private fun recordPosedCube(cube: CompiledCube, matrix: Matrix4f) {
        val idx = posedCount++
        if (idx >= posedCubes.size) {
            val next = posedCubes.size * 2
            posedCubes = posedCubes.copyOf(next)
            posedMatrices = Array(next) { i -> if (i < posedMatrices.size) posedMatrices[i] else Matrix4f() }
        }
        posedCubes[idx] = cube
        posedMatrices[idx].set(matrix)
    }

    private fun emitCube(
        compiled: CompiledCube, matrix: Matrix4f, mapping: UvMapping?, light: Int, overlay: Int, color: Int,
    ) {
        sink.startBox(compiled.boundsHash, matrix)
        val baseShape = if (mapping == null) compiled.shape else shapes.cube(compiled.cube, mapping)
        val shape = if (sink.posesOnGpu && matrix.isFinite) unglowingShape(baseShape) else null
        val drawnTexels = sink.drawnTexels
        val drawnShape = if (shape == null && drawnTexels != null) baseShape else null
        if (shape != null) sink.place(shape, matrix, color)
        else if (drawnShape != null && drawnTexels != null) {
            val faces = shapes.facesDrawnBy(drawnTexels, drawnShape)
            for (f in faces.indices) sink.face(drawnShape, faces[f], matrix, light, color)
        } else {
            fallbackPose.last().pose().set(matrix)
            compiled.cube.compile(fallbackPose.last(), mapping?.wrap(sink) ?: sink, light, overlay, color)
        }
    }

    private fun drawModel(
        compiled: CompiledPart, parent: Matrix4f, depth: Int, mapping: UvMapping?, light: Int, overlay: Int, color: Int, record: Boolean,
    ) {
        val part = compiled.part
        if (!part.visible) return
        if (depth >= modelMatrices.size) modelMatrices = modelMatrices.copyOf(modelMatrices.size * 2)
        val matrix = (modelMatrices[depth] ?: Matrix4f().also { modelMatrices[depth] = it }).set(parent)
        if (part.x != 0f || part.y != 0f || part.z != 0f) matrix.translate(part.x / 16f, part.y / 16f, part.z / 16f)
        if (part.xRot != 0f || part.yRot != 0f || part.zRot != 0f) matrix.rotateZYX(part.zRot, part.yRot, part.xRot)
        if (part.xScale != 1f || part.yScale != 1f || part.zScale != 1f) matrix.scale(part.xScale, part.yScale, part.zScale)
        if (!part.skipDraw) {
            val cubes = compiled.cubes
            for (i in cubes.indices) {
                val cube = cubes[i]
                if (record) recordPosedCube(cube, matrix)
                emitCube(cube, matrix, mapping, light, overlay, color)
            }
        }
        val children = compiled.children
        for (i in children.indices) drawModel(children[i], matrix, depth + 1, mapping, light, overlay, color, record)
    }

    private fun materialFlag(texture: Int) = if (textures.hasSidecarTextures(texture)) TerrainLayout.MATERIAL_TEXTURES_FLAG else 0

    private inline fun withBlockSprites(draw: () -> Unit) {
        sink.finish()
        sink.quadRadiance = blockQuadRadiance
        draw()
        sink.finish()
        sink.quadRadiance = null
    }

    private fun flushPatterns() {
        val surface = patterned ?: return
        patterned = null
        val texture = textures.registerComposite(surface.key()) { surface.composite(mc.resourceManager) }
        val bottom = surface.base ?: surface.masks.first()
        val layer = if (surface.base != null) TriangleRecord.LAYER_SOLID else TriangleRecord.LAYER_CUTOUT
        select(if (texture != null) FeatureMaterial(texture, layer, materialFlag(texture)) else bottom.material, surface.light)
        @Suppress("UNCHECKED_CAST") (surface.model as Model<Any>).setupAnim(surface.state)
        lastModel = null; lastState = null; posedCount = 0
        drawModel(
            shapes.compiled(surface.model.root()), surface.pose.pose(), 0, if (texture != null) null else bottom.sprite, surface.light, surface.overlay,
            if (texture != null) -1 else bottom.tint, record = false,
        )
    }

    private val flames = object : FlameFeatureRenderer(), VertexBuilderOverride {
        private val single = ArrayList<Submit>(1)
        override fun `lumina$vertexBuilder`(type: RenderType): VertexConsumer = select(type, loose = true)
        fun draw(submit: Submit) = withBlockSprites {
            single.clear(); single.add(submit); buildGroup(vanilla, single); single.clear()
        }
    }
    private val leashes = object : LeashFeatureRenderer(), VertexBuilderOverride {
        private val single = ArrayList<Submit>(1)
        override fun `lumina$vertexBuilder`(type: RenderType): VertexConsumer = select(type, loose = true)
        fun draw(submit: Submit) {
            single.clear(); single.add(submit); buildGroup(vanilla, single); single.clear()
        }
    }
    private val texts = object : TextFeatureRenderer(), VertexBuilderOverride {
        private val single = ArrayList<Submit>(1)
        var overrideSink: ((RenderType) -> VertexConsumer)? = null
        override fun `lumina$vertexBuilder`(type: RenderType): VertexConsumer = overrideSink?.invoke(type) ?: select(type)
        fun draw(submit: Submit) {
            single.clear(); single.add(submit); buildGroup(vanilla, single); single.clear()
        }
    }
    private val blockModels = object : ExtendedBlockModelFeatureRenderer(), VertexBuilderOverride {
        private val single = ArrayList<ExtendedBlockModelSubmit>(1)
        override fun `lumina$vertexBuilder`(type: RenderType): VertexConsumer = select(type)
        fun draw(submit: ExtendedBlockModelSubmit) {
            single.clear(); single.add(submit); buildGroup(vanilla, single); single.clear()
        }
    }
    private val movingBlocks = object : MovingBlockFeatureRenderer(), VertexBuilderOverride {
        private val single = ArrayList<Submit>(1)
        override fun `lumina$vertexBuilder`(type: RenderType): VertexConsumer = movingQuads.on(
            when (type) {
                RenderTypes.translucentMovingBlock() -> ChunkSectionLayer.TRANSLUCENT
                RenderTypes.cutoutMovingBlock() -> ChunkSectionLayer.CUTOUT
                else -> ChunkSectionLayer.SOLID
            },
        )

        fun draw(submit: Submit) {
            single.clear(); single.add(submit); buildGroup(vanilla, single); single.clear()
        }
    }

    private inner class Collector : SubmitNodeCollector {
        override fun order(order: Int): OrderedSubmitNodeCollector = this
        override fun submitShadow(pose: PoseStack, radius: Float, pieces: List<EntityRenderState.ShadowPiece>) = Unit
        override fun submitShapeOutline(
            pose: PoseStack, shape: VoxelShape, renderType: RenderType, color: Int, width: Float, occluded: Boolean,
        ) = Unit

        override fun submitGizmoPrimitives(group: DrawableGizmoPrimitives.Group, camera: CameraRenderState, onTop: Boolean) = Unit
        override fun <S : Any> submitCrumblingOverlay(
            model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType, light: Int, overlay: Int, tint: Int,
            crumbling: ModelFeatureRenderer.CrumblingOverlay,
        ) {
            if (!renderType.affectsCrumbling()) return
            val cracks = select(ModelBakery.DESTROY_TYPES[crumbling.progress])
            model.setupAnim(state)
            model.renderToBuffer(pose, SheetedDecalTextureGenerator(cracks, crumbling.cameraPose, 1f), 0, overlay, tint)
        }

        override fun submitBreakingBlockModel(
            pose: PoseStack, parts: List<BlockStateModelPart>, progress: Int, translucent: Boolean,
        ) = drawCracks(pose, parts, null, progress)

        override fun submitBreakingBlockModel(
            pose: PoseStack, parts: List<BlockStateModelPart>, mesh: Mesh, progress: Int, translucent: Boolean,
        ) = drawCracks(pose, parts, mesh, progress)

        private fun drawCracks(pose: PoseStack, parts: List<BlockStateModelPart>, mesh: Mesh?, progress: Int) {
            val cracks = ModelBakery.DESTROY_TYPES[progress]
            val at = pose.last().copy()
            val submit = ExtendedBlockModelSubmit(
                at, { cracks }, parts, mesh, BlockModelRenderState.EMPTY_TINTS, 0, OverlayTexture.NO_OVERLAY, -1, at,
            )
            sink.below { blockModels.draw(submit) }
            blockModels.draw(submit)
        }

        override fun submitQuadParticleGroup(particles: QuadParticleRenderState) = quadParticles(particles)

        override fun submitFlame(pose: PoseStack, state: EntityRenderState, rotation: Quaternionf) {
            lastCaptureCameraDependent = true
            flames.draw(FlameFeatureRenderer.Submit(pose.last(), state, rotation))
        }

        override fun submitLeash(pose: PoseStack, leash: EntityRenderState.LeashState) =
            leashes.draw(LeashFeatureRenderer.Submit(pose.last().pose(), leash))

        override fun submitMovingBlock(pose: PoseStack, state: MovingBlockRenderState, outline: Int) {
            LuminaRenderState.runWithOwnLightOnly(false) {
                movingQuads.begin(state, pose.last().pose(), LuminaConfig.reliefMode, stream.blocks)
                LuminaRenderState.buildForRays { movingBlocks.draw(MovingBlockFeatureRenderer.Submit(AT_REST, state, 0, false)) }
            }
        }

        override fun submitNameTag(
            pose: PoseStack, attachment: Vec3?, offset: Int, name: Component, seeThrough: Boolean, light: Int, camera: CameraRenderState,
        ) {
            if (attachment == null || isViewer || LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) return
            lastCaptureCameraDependent = true
            floatingText = true
            pose.pushPose()
            pose.translate(attachment.x, attachment.y + NAME_TAG_HEIGHT, attachment.z)
            pose.last().rotate(camera.orientation)
            pose.scale(NAME_TAG_SCALE, -NAME_TAG_SCALE, NAME_TAG_SCALE)
            val background = ARGB.color(vanilla.options().getBackgroundOpacity(NAME_TAG_BACKGROUND), 0)
            val placed = sink.streamPosesOnGpu && pose.last().pose().isFinite && textCache.place(
                NameTagKey(name, offset, background),
                pose.last().pose(),
                light = 0,
                bake = {
                    bakeTextRuns(
                        TextFeatureRenderer.Submit(
                            AT_REST, Font.DisplayMode.NORMAL, 0,
                            TextFeatureRenderer.Content.Text(-mc.font.width(name) / 2f, offset.toFloat(), name.visualOrderText, false, -1, background, 0),
                        ),
                    )
                },
            )
            if (!placed) {
                submitText(
                    pose, -mc.font.width(name) / 2f, offset.toFloat(), name.visualOrderText, false, Font.DisplayMode.NORMAL,
                    light, -1, background, 0,
                )
            }
            pose.popPose()
            floatingText = false
        }

        override fun submitText(
            pose: PoseStack, x: Float, y: Float, text: FormattedCharSequence, dropShadow: Boolean, displayMode: Font.DisplayMode,
            light: Int, color: Int, backgroundColor: Int, outlineColor: Int,
        ) {
            if (outlineColor == 0 && sink.streamPosesOnGpu && pose.last().pose().isFinite) {
                textKeyProbe.fill(text, x, y, dropShadow, displayMode, color, backgroundColor)
                val placed = textCache.place(
                    textKeyProbe,
                    pose.last().pose(),
                    light = if (floatingText) 0 else light,
                    freezeKey = textKeyProbe::freeze,
                    bake = {
                        bakeTextRuns(
                            TextFeatureRenderer.Submit(
                                AT_REST, displayMode, 0,
                                TextFeatureRenderer.Content.Text(x, y, text, dropShadow, color, backgroundColor, 0),
                            ),
                        )
                    },
                )
                if (placed) return
            }
            outlinedText = outlineColor != 0
            texts.draw(
                TextFeatureRenderer.Submit(
                    pose.last().pose(), displayMode, light,
                    TextFeatureRenderer.Content.Text(x, y, text, dropShadow, color, backgroundColor, outlineColor),
                ),
            )
            outlinedText = false
        }

        override fun submitTextBackground(
            pose: PoseStack, x0: Float, y0: Float, x1: Float, y1: Float, color: Int, displayMode: Font.DisplayMode, light: Int,
        ) = texts.draw(
            TextFeatureRenderer.Submit(
                pose.last().pose(), displayMode, light, TextFeatureRenderer.Content.StandaloneBackground(x0, y0, x1, y1, color),
            ),
        )

        override fun <S : Any> submitModel(
            model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType,
            light: Int, overlay: Int, tint: Int, uvMapping: UvMapping?, outline: Int,
        ) {
            if (collectPattern(model, state, pose.last(), renderType, light, overlay, tint, uvMapping)) return
            flushPatterns()
            val material = material(renderType) ?: return
            select(material, light)
            val compiled = shapes.compiled(model.root())
            val rootPose = pose.last().pose()
            val canCache = compiled.allParts.size <= 32
            if (canCache) {
                val visMask = compiled.visibilityMask()
                if (model === lastModel && state === lastState && visMask == lastVisMask && rootPose == lastModelRoot) {
                    for (i in 0..<posedCount) {
                        emitCube(checkNotNull(posedCubes[i]), posedMatrices[i], uvMapping, light, overlay, tint)
                    }
                    return
                }
                model.setupAnim(state)
                lastModel = model
                lastState = state
                lastVisMask = visMask
                lastModelRoot.set(rootPose)
                posedCount = 0
                drawModel(compiled, rootPose, 0, uvMapping, light, overlay, tint, record = true)
            } else {
                lastModel = null; lastState = null; posedCount = 0
                model.setupAnim(state)
                drawModel(compiled, rootPose, 0, uvMapping, light, overlay, tint, record = false)
            }
        }

        private fun collectPattern(
            model: Model<*>, state: Any, pose: PoseStack.Pose, type: RenderType, light: Int, overlay: Int, tint: Int, mapping: UvMapping?,
        ): Boolean {
            val mask = type.pipeline() === RenderPipelines.BANNER_PATTERN
            if (!mask && !(type.pipeline() === RenderPipelines.ENTITY_SOLID && (model is BannerFlagModel || model is ShieldModel))) return false
            val layer = PatternLayer(mapping as? TextureAtlasSprite ?: return false, material(type) ?: return false, tint)
            val current = patterned?.takeIf { mask && it.matches(model, state, pose) } ?: run {
                flushPatterns()
                PatternedSurface(model, state, pose.copy(), light, overlay, layer.takeIf { !mask }).also { patterned = it }
            }
            if (mask) current.masks += layer
            return true
        }

        override fun submitBlockModel(
            pose: PoseStack, renderType: RenderType, parts: List<BlockStateModelPart>,
            tintLayers: IntArray, light: Int, overlay: Int, outline: Int,
        ) = drawBlockModel(ExtendedBlockModelSubmit(pose.last(), { renderType }, parts, null, tintLayers, light, overlay, -1, null))

        override fun submitBlockModel(
            pose: PoseStack, renderTypes: Function<ChunkSectionLayer, RenderType>, translucent: Boolean, parts: List<BlockStateModelPart>,
            mesh: Mesh?, tintLayers: IntArray, light: Int, overlay: Int, outline: Int,
        ) = drawBlockModel(ExtendedBlockModelSubmit(pose.last(), renderTypes::apply, parts, mesh, tintLayers, light, overlay, -1, null))

        private fun drawBlockModel(submit: ExtendedBlockModelSubmit) = withBlockSprites { blockModels.draw(submit) }

        override fun submitItem(
            pose: PoseStack, displayContext: ItemDisplayContext, light: Int, overlay: Int, outline: Int,
            tintLayers: IntArray, itemQuads: ItemQuads, foilType: ItemStackRenderState.FoilType,
        ) {
            if (placeItem(pose, light, tintLayers, itemQuads, foilType)) return
            quadInstance.setLightCoords(light); quadInstance.setOverlayCoords(overlay)
            for (quad in itemQuads.all()) {
                val info = quad.materialInfo()
                val type = when (foilType) {
                    ItemStackRenderState.FoilType.NONE -> info.itemRenderType()
                    ItemStackRenderState.FoilType.STANDARD -> info.itemGlintRenderType()
                    ItemStackRenderState.FoilType.SPECIAL -> info.itemGlintSpecialRenderType()
                }
                quadInstance.setColor(tintLayers.getOrElse(info.tintIndex()) { -1 })
                select(type).putBakedQuad(pose.last(), quad, quadInstance)
            }
        }

        private fun placeItem(
            pose: PoseStack, light: Int, tintLayers: IntArray, quads: ItemQuads, foil: ItemStackRenderState.FoilType,
        ): Boolean {
            val matrix = pose.last().pose()
            val groups = shapes.item(quads)?.takeIf { matrix.isFinite } ?: return false
            if (!sink.streamPosesOnGpu) return false
            for (group in groups) {
                val mat = material(group.renderType(foil)) ?: continue
                if (!mat.gpuPosable || mat.drawnTexels != null) return false
            }
            for (group in groups) {
                val mat = material(group.renderType(foil)) ?: continue
                select(mat, light = light, radiance = group.radiance)
                sink.place(group.shape, matrix, tintLayers.getOrElse(group.tintIndex) { -1 })
            }
            return true
        }

        override fun submitCustomGeometry(
            pose: PoseStack, renderType: RenderType, renderer: SubmitNodeCollector.CustomGeometryRenderer,
        ) {
            val material = material(renderType) ?: return
            renderer.render(pose.last(), select(material, loose = true))
        }
    }

    private fun unglowingShape(shape: FeatureShape?): FeatureShape? = shape
        ?.takeUnless { s -> sink.glowSheet?.let { shapes.glowsOn(it, s) } == true }

    private data class NameTagKey(val name: Component, val offset: Int, val background: Int)

    private class FrozenFormattedTextKey(
        val codePoints: IntArray,
        val styles: Array<Style>,
        val xBits: Int,
        val yBits: Int,
        val dropShadow: Boolean,
        val displayMode: Font.DisplayMode,
        val color: Int,
        val backgroundColor: Int,
        val hash: Int,
    ) {
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = when (other) {
            this -> true
            is FrozenFormattedTextKey -> hash == other.hash && xBits == other.xBits && yBits == other.yBits &&
                dropShadow == other.dropShadow && displayMode == other.displayMode &&
                color == other.color && backgroundColor == other.backgroundColor &&
                codePoints.contentEquals(other.codePoints) && styles.contentEquals(other.styles)
            is TextKeyProbe -> other.matches(this)
            else -> false
        }
    }

    private class TextKeyProbe {
        var codePoints = IntArray(64)
        var styles = arrayOfNulls<Style>(64)
        var len = 0
        var xBits = 0
        var yBits = 0
        var dropShadow = false
        var displayMode = Font.DisplayMode.NORMAL
        var color = 0
        var backgroundColor = 0
        var hash = 0

        fun fill(
            text: FormattedCharSequence, x: Float, y: Float, dropShadow: Boolean,
            displayMode: Font.DisplayMode, color: Int, backgroundColor: Int,
        ) {
            len = 0
            xBits = x.toRawBits(); yBits = y.toRawBits()
            this.dropShadow = dropShadow; this.displayMode = displayMode
            this.color = color; this.backgroundColor = backgroundColor
            var h = xBits
            h = 31 * h + yBits
            h = 31 * h + if (dropShadow) 1231 else 1237
            h = 31 * h + displayMode.ordinal
            h = 31 * h + color
            h = 31 * h + backgroundColor
            text.accept { _, style, cp ->
                if (len == codePoints.size) {
                    val next = codePoints.size * 2
                    codePoints = codePoints.copyOf(next)
                    styles = styles.copyOf(next)
                }
                codePoints[len] = cp
                styles[len] = style
                len++
                h = 31 * h + cp
                h = 31 * h + style.hashCode()
                true
            }
            hash = h
        }

        fun matches(other: FrozenFormattedTextKey): Boolean {
            if (hash != other.hash || len != other.codePoints.size ||
                xBits != other.xBits || yBits != other.yBits ||
                dropShadow != other.dropShadow || displayMode != other.displayMode ||
                color != other.color || backgroundColor != other.backgroundColor
            ) return false
            for (i in 0..<len) if (codePoints[i] != other.codePoints[i] || styles[i] != other.styles[i]) return false
            return true
        }

        fun freeze(): FrozenFormattedTextKey = FrozenFormattedTextKey(
            codePoints.copyOf(len),
            Array(len) { checkNotNull(styles[it]) },
            xBits, yBits, dropShadow, displayMode, color, backgroundColor, hash,
        )

        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is FrozenFormattedTextKey && matches(other)
    }

    private val textKeyProbe = TextKeyProbe()
    private class TextRun(val material: FeatureMaterial, val argbColor: Int, val shape: FeatureShape)
    private class CachedTextEntry(var seenFrame: Int, var baked: Boolean = false, var runs: List<TextRun>? = null)

    private inner class TextShapeCache {
        private val entries = HashMap<Any, CachedTextEntry>()
        private var frame = 0

        fun clear() = entries.clear()

        fun beginFrame() {
            val prev = frame++
            if (entries.isEmpty()) return
            val it = entries.values.iterator()
            while (it.hasNext()) if (it.next().seenFrame < prev) it.remove()
        }

        inline fun place(
            key: Any, matrix: Matrix4fc, light: Int,
            freezeKey: () -> Any = { key }, bake: () -> List<TextRun>?,
        ): Boolean {
            val entry = entries[key]
            if (entry == null) {
                entries[freezeKey()] = CachedTextEntry(frame)
                return false
            }
            entry.seenFrame = frame
            if (!entry.baked) {
                entry.baked = true
                entry.runs = bake()
            }
            val runs = entry.runs ?: return false
            for (run in runs) {
                select(run.material, light = light)
                sink.place(run.shape, matrix, run.argbColor)
            }
            return true
        }
    }

    private class TextRunCollector : VertexConsumer {
        private class QuadBuf(val material: FeatureMaterial, val argbColor: Int) {
            var pos = FloatArray(12 * 8)
            var uv = FloatArray(8 * 8)
            var count = 0
            fun add(p: FloatArray, u: FloatArray) {
                val po = count * 12
                val uo = count * 8
                if (pos.size < po + 12) pos = pos.copyOf(pos.size * 2)
                if (uv.size < uo + 8) uv = uv.copyOf(uv.size * 2)
                p.copyInto(pos, po, 0, 12)
                u.copyInto(uv, uo, 0, 8)
                count++
            }
        }

        private val pos = FloatArray(12)
        private val uv = FloatArray(8)
        private val col = IntArray(4)
        private val corner = Vector3f()
        private var mat: FeatureMaterial? = null
        private var corners = 0
        private var open = false
        var invalid = false
        private val groups = ArrayList<QuadBuf>()

        fun reset() {
            mat = null; corners = 0; open = false; invalid = false; groups.clear()
        }

        fun selectMaterial(m: FeatureMaterial?): VertexConsumer {
            finishVertex()
            corners = 0
            if (m != null && (m.topology != PrimitiveTopology.QUADS || m.wrapsV || m.defaultColor != -1)) {
                invalid = true
                mat = null
                return this
            }
            mat = m
            return this
        }

        fun finish() {
            finishVertex()
            corners = 0
        }

        fun buildRuns(): List<TextRun>? {
            finish()
            if (invalid) return null
            val out = ArrayList<TextRun>(groups.size)
            for (g in groups) {
                val shape = FeatureShape.of(g.count) { face, c, put ->
                    val po = face * 12 + c * 3
                    val uo = face * 8 + c * 2
                    put(g.pos[po], g.pos[po + 1], g.pos[po + 2], g.uv[uo], g.uv[uo + 1])
                } ?: return null
                out += TextRun(g.material, g.argbColor, shape)
            }
            return out
        }

        override fun addVertex(pose: Matrix4fc, x: Float, y: Float, z: Float): VertexConsumer {
            pose.transformPosition(x, y, z, corner)
            return addVertex(corner.x, corner.y, corner.z)
        }

        override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer {
            finishVertex()
            val m = mat ?: return this
            pos[corners * 3] = x; pos[corners * 3 + 1] = y; pos[corners * 3 + 2] = z
            uv[corners * 2] = 0f; uv[corners * 2 + 1] = 0f
            col[corners] = m.defaultColor
            open = true
            return this
        }

        private fun finishVertex() {
            if (!open) return
            open = false
            corners++
            if (corners == 4) {
                val m = mat
                if (m != null) {
                    val c = col[0]
                    if (c != col[1] || c != col[2] || c != col[3]) {
                        invalid = true
                    } else {
                        var buf: QuadBuf? = null
                        for (i in groups.indices) {
                            val g = groups[i]
                            if (g.material === m && g.argbColor == c) {
                                buf = g; break
                            }
                        }
                        if (buf == null) buf = QuadBuf(m, c).also { groups += it }
                        buf.add(pos, uv)
                    }
                }
                corners = 0
            }
        }

        override fun setColor(r: Int, g: Int, b: Int, a: Int): VertexConsumer = setColor(ARGB.color(a, r, g, b))
        override fun setColor(color: Int): VertexConsumer {
            col[corners] = color; return this
        }

        override fun setUv(u: Float, v: Float): VertexConsumer {
            uv[corners * 2] = u.coerceIn(0f, 1f); uv[corners * 2 + 1] = v.coerceIn(0f, 1f); return this
        }

        override fun setUv2(u: Int, v: Int): VertexConsumer = this
        override fun setUv1(u: Int, v: Int): VertexConsumer = this
        override fun setUv3(u: Float, v: Float): VertexConsumer = this
        override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer = this
        override fun setNormal(pose: PoseStack.Pose, x: Float, y: Float, z: Float): VertexConsumer = this
        override fun setLineWidth(width: Float): VertexConsumer = this
    }

    private val textRunCollector = TextRunCollector()

    private fun bakeTextRuns(submit: TextFeatureRenderer.Submit): List<TextRun>? {
        textRunCollector.reset()
        texts.overrideSink = { type -> textRunCollector.selectMaterial(material(type)) }
        try {
            texts.draw(submit)
        } finally {
            texts.overrideSink = null
        }
        return textRunCollector.buildRuns()
    }

    private companion object {
        val logger = LoggerFactory.getLogger("lumina-capture")
        val UNTRACED_MATERIAL = FeatureMaterial(-1, 0)
        /** Banners and shields are drawn as one flattened texture that carries its own material. */
        val PATTERN_SHEETS = setOf(Sheets.BANNER_SHEET, Sheets.SHIELD_SHEET)
        const val COLOR_TEXTURE = "Sampler0"
        const val ALPHA_CUTOUT = "ALPHA_CUTOUT"
        const val NAME_TAG_HEIGHT = 0.5
        const val NAME_TAG_SCALE = 0.025f
        const val NAME_TAG_BACKGROUND = 0.25f
        val AT_REST = Matrix4f()
        val PORTAL_COLOR = ARGB.colorFromFloat(1f, 0.022087f, 0.098399f, 0.110818f)
        val TRACED_TOPOLOGIES = setOf(PrimitiveTopology.QUADS, PrimitiveTopology.TRIANGLES, PrimitiveTopology.TRIANGLE_STRIP)
        val UNTRACED = setOf(RenderPipelines.GLINT, RenderPipelines.WATER_MASK, RenderPipelines.OIT_WATER_MASK)
        val TEXT = setOf(RenderPipelines.TEXT, RenderPipelines.TEXT_SEE_THROUGH, RenderPipelines.TEXT_POLYGON_OFFSET)
        val GRAYSCALE_TEXT = setOf(
            RenderPipelines.TEXT_GRAYSCALE, RenderPipelines.TEXT_GRAYSCALE_SEE_THROUGH, RenderPipelines.TEXT_GRAYSCALE_POLYGON_OFFSET,
        )
        val BEAMS = setOf(
            RenderPipelines.BEACON_BEAM_OPAQUE, RenderPipelines.BEACON_BEAM_TRANSLUCENT, RenderPipelines.END_CRYSTAL_BEAM,
        )

        /** Vanilla's shape builders never touch the lightmap or upload buffer their context carries. */
        @Suppress("UNCHECKED_CAST")
        fun <T> unusedByGeometry(): T = null as T
    }
}

package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissiveSprites
import me.snowmii.lumina.materials.TextureMaterials
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.session.LuminaRenderState
import me.snowmii.lumina.scene.terrain.MovingBlockQuads
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.textures.BindlessTextureRegistry
import net.fabricmc.fabric.api.client.renderer.v1.mesh.Mesh
import net.fabricmc.fabric.api.client.renderer.v1.render.submit.ExtendedBlockModelSubmit
import net.fabricmc.fabric.api.client.renderer.v1.sprite.SpriteFinder
import net.fabricmc.fabric.impl.client.indigo.renderer.render.ExtendedBlockModelFeatureRenderer
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.model.Model
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.`object`.banner.BannerFlagModel
import net.minecraft.client.model.`object`.equipment.ShieldModel
import net.minecraft.client.renderer.OrderedSubmitNodeCollector
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.Sheets
import net.minecraft.client.renderer.SubmitNodeCollector
import net.minecraft.client.renderer.block.MovingBlockRenderState
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.blockentity.BeaconRenderer
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.blockentity.state.SignRenderState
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
import net.minecraft.client.renderer.state.OptionsRenderState
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.TickableTexture
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.ItemQuads
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import net.minecraft.util.FormattedCharSequence
import net.minecraft.util.LightCoordsUtil
import net.minecraft.util.Util
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.slf4j.LoggerFactory
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/** Vanilla draws these at full brightness wherever they are: eyes, beams, lightning, energy. */
internal fun RenderType.ignoresWorldLight(): Boolean = !state.useLightmap || "EMISSIVE" in pipeline().shaderDefines.flags()

internal class FeatureCapture(private val textures: BindlessTextureRegistry, private val shapes: FeatureShapes) {
    private val mc = Minecraft.getInstance()
    private val sink = FeatureSink()
    private val collector = Collector()
    private val pose = PoseStack()
    private val quadInstance = QuadInstance()
    private val materials = IdentityHashMap<RenderType, FeatureMaterial?>()
    private val failed = HashSet<Class<*>>()
    private val rayOptions = OptionsRenderState().apply { ambientOcclusion = false }
    private val movingQuads = MovingBlockQuads()
    private lateinit var stream: FeatureStream
    private lateinit var vanilla: FeatureFrameContext
    private lateinit var camera: CameraRenderState
    private lateinit var blockSprites: SpriteFinder
    private var ownerLight = 0f
    private var floatingText = false
    private var outlinedText = false
    private var isViewer = false
    private var patterned: PatternedSurface? = null

    fun beginFrame() {
        val frame = mc.gameRenderer.gameRenderState()
        camera = frame.levelRenderState.cameraRenderState
        blockSprites = (mc.textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS) as TextureAtlas).spriteFinder()
        rayOptions.cutoutLeaves = frame.optionsRenderState.cutoutLeaves
        vanilla = FeatureFrameContext(
            rayOptions, mc.font, mc.modelManager.blockStateModelSet, mc.blockColors, mc.textureManager, mc.atlasManager,
            unusedByGeometry(), unusedByGeometry(),
        )
    }

    fun forgetMaterials() {
        materials.clear(); shapes.forgetMaterials()
    }

    fun rendererOf(be: BlockEntity): BlockEntityRenderer<BlockEntity, BlockEntityRenderState>? =
        mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(be)
            ?.takeIf { !it.shouldRenderOffScreen() || it is BeaconRenderer<*> }

    fun blockEntity(be: BlockEntity, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream) {
        if (!be.hasLevel() || !be.type.isValid(be.blockState)) return
        val renderer = rendererOf(be) ?: return
        val kind = if (be is PistonMovingBlockEntity) LightOwner.Kind.BLOCK else LightOwner.Kind.BLOCK_ENTITY
        capture(renderer, stream, kind, be.blockPos.asLong()) {
            sink.litBelow = (checkNotNull(be.level).maxY + 1 - originY).toFloat()
            val state = renderer.createRenderState()
            renderer.extractRenderState(be, state, partialTick, camera.pos, null)
            state.lightCoords = 0
            if (state is SignRenderState) state.drawOutline = true
            ownerLight = Emission.levelFaceRadiance(be.blockState.lightEmission)
            val pos = be.blockPos
            pose.translate((pos.x - originX).toFloat(), (pos.y - originY).toFloat(), (pos.z - originZ).toFloat())
            renderer.submit(state, pose, collector, camera)
        }
    }

    fun entity(
        entity: Entity, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream, viewer: Boolean,
    ) {
        val dispatcher = mc.entityRenderDispatcher
        capture(dispatcher.getRenderer(entity), stream, LightOwner.Kind.ENTITY, entity.id.toLong()) {
            val state = dispatcher.extractEntity(entity, partialTick)
            if (state is TextDisplayEntityRenderState && LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) return@capture
            isViewer = viewer
            dispatcher.submit(state, camera, state.x - originX, state.y - originY, state.z - originZ, pose, collector)
        }
    }

    fun particles(particles: QuadParticleRenderState, originX: Int, originY: Int, originZ: Int, stream: FeatureStream) {
        val dx = (camera.pos.x - originX).toFloat()
        val dy = (camera.pos.y - originY).toFloat()
        val dz = (camera.pos.z - originZ).toFloat()
        for ((layer, storage) in particles.particles) {
            val texture = textureIndex(layer.textureAtlasLocation()) ?: continue
            val material = TriangleRecord.LAYER_CUTOUT or TriangleRecord.packFeatureMaterial(
                texture, TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
            )
            storage.forEachParticle { x, y, z, qx, qy, qz, qw, scale, u0, u1, v0, v1, color, light ->
                if (ARGB.alpha(color) != 0) stream.addParticle(
                    x + dx, y + dy, z + dz, scale, qx, qy, qz, qw, u0, u1, v0, v1, material, ARGB.toABGR(color),
                    TriangleRecord.packEmission(Emission.levelFaceRadiance(LightCoordsUtil.block(light))),
                )
            }
        }
    }

    private inline fun capture(renderer: Any, stream: FeatureStream, kind: LightOwner.Kind, ownerId: Long, crossinline submit: () -> Unit) {
        this.stream = stream
        stream.startOwner(kind, ownerId)
        sink.begin(stream)
        pose.setIdentity()
        ownerLight = 0f; floatingText = false; outlinedText = false; isViewer = false; patterned = null
        try {
            LuminaRenderState.withOwnLightOnly(true) {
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
        if (material == null) return sink.select(null)
        val unlit = if (!material.unlit) 0f else if (ownerLight > 0f) ownerLight else Emission.FULLY_LIT_RADIANCE
        return sink.select(
            material, maxOf(radiance, unlit, Emission.drawnGlow(light)), lightGlows = !floatingText,
            bothSides = loose && material.unculled, givesLight = !outlinedText || material.raised,
        )
    }

    private fun material(type: RenderType): FeatureMaterial? {
        if (!materials.containsKey(type)) materials[type] = resolve(type)
        return materials[type]
    }

    private fun resolve(type: RenderType): FeatureMaterial? {
        val pipeline = type.pipeline()
        val topology = type.primitiveTopology()
        if (type.isOutline || pipeline in UNTRACED || topology !in TRACED_TOPOLOGIES) return null
        val portal = pipeline === RenderPipelines.END_PORTAL || pipeline === RenderPipelines.END_GATEWAY
        val location = type.state.textures[COLOR_TEXTURE].takeIf { !portal }?.location()
        val texture = if (location == null) textures.whiteTextureIndex else textureIndex(location) ?: return null
        val unlit = type.ignoresWorldLight()
        val pattern = pipeline === RenderPipelines.BANNER_PATTERN
        val layer = when {
            type.hasBlending() && !unlit && !pattern -> TriangleRecord.LAYER_TRANSLUCENT
            type.hasBlending() || pattern || pipeline.shaderDefines.values().containsKey(ALPHA_CUTOUT) -> TriangleRecord.LAYER_CUTOUT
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
            raised = unlit || pipeline === RenderPipelines.TEXT_POLYGON_OFFSET || pipeline === RenderPipelines.TEXT_GRAYSCALE_POLYGON_OFFSET,
            wrapsV = pipeline in BEAMS,
            defaultColor = if (portal) PORTAL_COLOR else -1,
            glowSheet = location?.takeIf(Emission::sheetGlows),
            drawnTexels = location?.takeIf { unlit }?.let(::drawnTexels),
        )
    }

    private fun drawnTexels(location: Identifier): CompletableFuture<DrawnTexels?>? {
        val file = mc.resourceManager.getResource(location).orElse(null) ?: return null
        return CompletableFuture.supplyAsync({
            file.open().use(NativeImage::read).use { DrawnTexels(it.width, it.height) { x, y -> ARGB.alpha(it.getPixel(x, y)) != 0 } }
        }, Util.backgroundExecutor()).exceptionally {
            logger.warn("Drawing all of {}", location, it)
            null
        }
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

    private fun drawModel(root: ModelPart, pose: PoseStack, mapping: UvMapping?, light: Int, overlay: Int, color: Int) {
        if (!root.visible) return
        pose.pushPose()
        root.translateAndRotate(pose)
        if (!root.skipDraw) for (cube in root.cubes) {
            val matrix = pose.last().pose()
            val shape = if (sink.posesOnGpu && matrix.isFinite) unglowingShape(cube, mapping) else null
            val drawnTexels = sink.drawnTexels
            val drawnShape = if (shape == null && drawnTexels != null) shapes.cube(cube, mapping) else null
            if (shape != null) sink.place(shape, matrix, color)
            else if (drawnShape != null) shapes.facesDrawnBy(checkNotNull(drawnTexels), drawnShape).forEach {
                sink.face(drawnShape, it, matrix, light, color)
            } else cube.compile(pose.last(), mapping?.wrap(sink) ?: sink, light, overlay, color)
        }
        for (child in root.children.values) drawModel(child, pose, mapping, light, overlay, color)
        pose.popPose()
    }

    private fun materialFlag(texture: Int) = if (textures.hasSidecarTextures(texture)) TerrainLayout.MATERIAL_TEXTURES_FLAG else 0

    private fun flushPatterns() {
        val surface = patterned ?: return
        patterned = null
        val texture = textures.registerComposite(surface.key()) { surface.composite(mc.resourceManager) }
        val bottom = surface.base ?: surface.masks.first()
        val layer = if (surface.base != null) TriangleRecord.LAYER_SOLID else TriangleRecord.LAYER_CUTOUT
        select(if (texture != null) FeatureMaterial(texture, layer, materialFlag(texture)) else bottom.material, surface.light)
        @Suppress("UNCHECKED_CAST") (surface.model as Model<Any>).setupAnim(surface.state)
        val pose = PoseStack().also { it.last().set(surface.pose) }
        drawModel(
            surface.model.root(), pose, if (texture != null) null else bottom.sprite, surface.light, surface.overlay,
            if (texture != null) -1 else bottom.tint,
        )
    }

    private val flames = object : FlameFeatureRenderer() {
        override fun getVertexBuilder(type: RenderType): VertexConsumer = select(type, radiance = 1f, loose = true)
        fun draw(submit: Submit) = buildGroup(vanilla, listOf(submit))
    }
    private val leashes = object : LeashFeatureRenderer() {
        override fun getVertexBuilder(type: RenderType): VertexConsumer = select(type, loose = true)
        fun draw(submit: Submit) = buildGroup(vanilla, listOf(submit))
    }
    private val texts = object : TextFeatureRenderer() {
        override fun getVertexBuilder(type: RenderType): VertexConsumer = select(type)
        fun draw(submit: Submit) = buildGroup(vanilla, listOf(submit))
    }
    private val blockModels = object : ExtendedBlockModelFeatureRenderer() {
        override fun getVertexBuilder(type: RenderType): VertexConsumer = select(type)
        fun draw(submit: ExtendedBlockModelSubmit) = buildGroup(vanilla, listOf(submit))
    }
    private val movingBlocks = object : MovingBlockFeatureRenderer() {
        override fun getVertexBuilder(type: RenderType): VertexConsumer = movingQuads.on(
            when (type) {
                RenderTypes.translucentMovingBlock() -> ChunkSectionLayer.TRANSLUCENT
                RenderTypes.cutoutMovingBlock() -> ChunkSectionLayer.CUTOUT
                else -> ChunkSectionLayer.SOLID
            },
        )

        fun draw(submit: Submit) = buildGroup(vanilla, listOf(submit))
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
        ) = Unit

        override fun submitBreakingBlockModel(
            pose: PoseStack, parts: List<BlockStateModelPart>, progress: Int, translucent: Boolean,
        ) = Unit

        override fun submitQuadParticleGroup(particles: QuadParticleRenderState) = Unit

        override fun submitFlame(pose: PoseStack, state: EntityRenderState, rotation: Quaternionf) =
            flames.draw(FlameFeatureRenderer.Submit(pose.last(), state, rotation))

        override fun submitLeash(pose: PoseStack, leash: EntityRenderState.LeashState) =
            leashes.draw(LeashFeatureRenderer.Submit(pose.last().pose(), leash))

        override fun submitMovingBlock(pose: PoseStack, state: MovingBlockRenderState, outline: Int) {
            LuminaRenderState.withOwnLightOnly(false) {
                movingQuads.begin(state, pose.last().pose(), LuminaConfig.reliefMode, stream.blocks)
                LuminaRenderState.buildForRays { movingBlocks.draw(MovingBlockFeatureRenderer.Submit(AT_REST, state, 0, false)) }
            }
        }

        override fun submitNameTag(
            pose: PoseStack, attachment: Vec3?, offset: Int, name: Component, seeThrough: Boolean, light: Int, camera: CameraRenderState,
        ) {
            if (attachment == null || isViewer || LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) return
            floatingText = true
            pose.pushPose()
            pose.translate(attachment.x, attachment.y + NAME_TAG_HEIGHT, attachment.z)
            pose.last().rotate(camera.orientation)
            pose.scale(NAME_TAG_SCALE, -NAME_TAG_SCALE, NAME_TAG_SCALE)
            val background = ARGB.color(vanilla.options().getBackgroundOpacity(NAME_TAG_BACKGROUND), 0)
            submitText(
                pose, -mc.font.width(name) / 2f, offset.toFloat(), name.visualOrderText, false, Font.DisplayMode.NORMAL,
                light, -1, background, 0,
            )
            pose.popPose()
            floatingText = false
        }

        override fun submitText(
            pose: PoseStack, x: Float, y: Float, text: FormattedCharSequence, dropShadow: Boolean, displayMode: Font.DisplayMode,
            light: Int, color: Int, backgroundColor: Int, outlineColor: Int,
        ) {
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
            model.setupAnim(state)
            drawModel(model.root(), pose, uvMapping, light, overlay, tint)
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

        private fun drawBlockModel(submit: ExtendedBlockModelSubmit) {
            sink.quadRadiance = { uvs ->
                val sprite = blockSprites.find((uvs[0] + uvs[4]) / 2f, (uvs[1] + uvs[5]) / 2f)
                Emission.spriteRadiance(sprite, uvs, EmissiveSprites.exclusiveSpriteEmission(sprite))
            }
            blockModels.draw(submit)
            sink.finish()
            sink.quadRadiance = null
        }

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
            if (!sink.streamPosesOnGpu || Emission.drawnGlow(light) > 0f) return false
            for (group in groups) {
                val mat = material(group.renderType(foil)) ?: continue
                if (!mat.gpuPosable || mat.unlit || group.radiance > 0f) return false
            }
            for (group in groups) {
                val mat = material(group.renderType(foil)) ?: continue
                select(mat)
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

    private fun unglowingShape(cube: ModelPart.Cube, mapping: UvMapping?): FeatureShape? = shapes.cube(cube, mapping)
        ?.takeUnless { shape -> sink.glowSheet?.let { shapes.glowsOn(it, shape) } == true }

    private companion object {
        val logger = LoggerFactory.getLogger("lumina-capture")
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

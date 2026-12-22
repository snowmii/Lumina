package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissiveSprites
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.session.LuminaRenderState
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.textures.PatchedTextureSpec
import me.snowmii.lumina.vk.commands.Rgba8Patch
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
import net.minecraft.client.renderer.state.OptionsRenderState
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.ItemQuads
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.util.ARGB
import net.minecraft.util.FormattedCharSequence
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Quaternionf
import org.slf4j.LoggerFactory
import java.util.IdentityHashMap
import java.util.function.Function

internal class FeatureCapture(private val textures: BindlessTextureRegistry, private val shapes: FeatureShapes) {
    private val mc = Minecraft.getInstance()
    private val sink = FeatureSink()
    private val collector = Collector()
    private val pose = PoseStack()
    private val quadInstance = QuadInstance()
    private val materials = IdentityHashMap<RenderType, FeatureMaterial?>()
    private val failed = HashSet<Class<*>>()
    private val rayOptions = OptionsRenderState().apply { ambientOcclusion = false }
    private lateinit var vanilla: FeatureFrameContext
    private lateinit var camera: CameraRenderState
    private lateinit var blockSprites: SpriteFinder
    private var entityGlow = 0f
    private var ownerLight = 0f
    private var floatingText = false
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

    fun forgetMaterials() = materials.clear()

    fun rendererOf(be: BlockEntity): BlockEntityRenderer<BlockEntity, BlockEntityRenderState>? =
        mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(be)
            ?.takeIf { !it.shouldRenderOffScreen() || it is BeaconRenderer<*> }

    fun blockEntity(be: BlockEntity, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream) {
        if (!be.hasLevel() || !be.type.isValid(be.blockState)) return
        val renderer = rendererOf(be) ?: return
        capture(renderer, stream) {
            val state = renderer.createRenderState()
            renderer.extractRenderState(be, state, partialTick, camera.pos, null)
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
        capture(dispatcher.getRenderer(entity), stream) {
            val state = dispatcher.extractEntity(entity, partialTick)
            if (state is TextDisplayEntityRenderState && LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) return@capture
            entityGlow = maxOf(Emission.entitySelfEmission(dispatcher, entity), Emission.displayBrightness(state))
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

    private inline fun capture(renderer: Any, stream: FeatureStream, submit: () -> Unit) {
        sink.begin(stream)
        pose.setIdentity()
        entityGlow = 0f; ownerLight = 0f; floatingText = false; isViewer = false; patterned = null
        try {
            submit()
            flushPatterns()
            sink.finish()
        } catch (failure: Exception) {
            while (!pose.isEmpty) pose.popPose()
            if (failed.add(renderer.javaClass)) logger.warn("Not fully tracing {}: its renderer failed", renderer.javaClass.name, failure)
        }
    }

    private fun select(type: RenderType, blockLight: Float = 0f, loose: Boolean = false): VertexConsumer =
        select(material(type), blockLight, loose)

    /** Real block light makes a surface a light source; other glow is only seen directly. Loose surfaces have no inside to hide. */
    private fun select(material: FeatureMaterial?, blockLight: Float = 0f, loose: Boolean = false): VertexConsumer {
        if (material == null) return sink.select(null)
        val source = maxOf(blockLight, if (material.unlit) ownerLight else 0f)
        val glow = Emission.diffuseGlow(maxOf(if (material.unlit) 1f else 0f, entityGlow))
        val glowingText = material.text && !floatingText
        return sink.select(material, if (source > 0f) source else glow, source == 0f && (glow > 0f || glowingText), glowingText, loose && material.unculled)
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
        val texture = type.state.textures[COLOR_TEXTURE].takeIf { !portal }
            ?.let { textureIndex(it.location()) ?: return null } ?: textures.whiteTextureIndex
        val unlit = !type.state.useLightmap
        val pattern = pipeline === RenderPipelines.BANNER_PATTERN
        val layer = when {
            type.hasBlending() && !unlit && !pattern -> TriangleRecord.LAYER_TRANSLUCENT
            type.hasBlending() || pattern || pipeline.shaderDefines.values().containsKey(ALPHA_CUTOUT) -> TriangleRecord.LAYER_CUTOUT
            else -> TriangleRecord.LAYER_SOLID
        }
        return FeatureMaterial(
            texture, layer,
            textureFlags = (if (pipeline in GRAYSCALE_TEXT) TerrainLayout.GRAYSCALE_TEXTURE_FLAG else 0) or
                if (textures.hasSidecarTextures(texture)) TerrainLayout.MATERIAL_TEXTURES_FLAG else 0,
            topology = topology,
            unlit = unlit,
            unculled = !pipeline.isCull,
            text = pipeline in TEXT || pipeline in GRAYSCALE_TEXT,
            raised = pipeline === RenderPipelines.TEXT_POLYGON_OFFSET || pipeline === RenderPipelines.TEXT_GRAYSCALE_POLYGON_OFFSET,
            wrapsV = pipeline in BEAMS,
            defaultColor = if (portal) PORTAL_COLOR else -1,
        )
    }

    private fun textureIndex(location: Identifier): Int? {
        val texture = mc.textureManager.getTexture(location)
        val view = texture.textureView
        if (view.isClosed) return null
        return if (texture is TextureAtlas) textures.register(view)
        else textures.register(view, MATERIAL_TEXTURES) { loadMaterialTextures(mc.resourceManager, location, texture) }
    }

    private fun loadMaterialTextures(
        resources: ResourceManager, id: Identifier, texture: AbstractTexture,
    ): (() -> List<PatchedTextureSpec>?)? {
        if (!BlockAtlasIngest.mayHaveCompanion(resources, id)) return null
        val w = texture.textureView.getWidth(0)
        val h = texture.textureView.getHeight(0)
        if (w <= 0 || h <= 0) return null
        return {
            val (normal, specular) = BlockAtlasIngest.loadCompanionPair(resources, id, w, h, w, h)
            try {
                if (normal == null && specular == null) null else listOf(
                    materialTexture(w, h, 0xFF8080FF.toInt()) { x, y -> normal?.image?.getPixel(x, y) ?: 0xFF8080FF.toInt() },
                    materialTexture(w, h, 0xDAFFFF0A.toInt()) { x, y -> specular?.image?.getPixel(x, y) ?: 0xDAFF000A.toInt() },
                )
            } finally {
                normal?.close(); specular?.close()
            }
        }
    }

    private inline fun materialTexture(w: Int, h: Int, clear: Int, pixel: (Int, Int) -> Int): PatchedTextureSpec {
        val rgba = ByteArray(w * h * 4)
        for (y in 0..<h) for (x in 0..<w) {
            val argb = pixel(x, y)
            val o = (y * w + x) * 4
            rgba[o] = (argb ushr 16).toByte(); rgba[o + 1] = (argb ushr 8).toByte()
            rgba[o + 2] = argb.toByte(); rgba[o + 3] = (argb ushr 24).toByte()
        }
        return PatchedTextureSpec(w, h, clear, listOf(Rgba8Patch(0, 0, w, h, rgba)))
    }

    private fun drawModel(root: ModelPart, pose: PoseStack, mapping: UvMapping?, light: Int, overlay: Int, color: Int) {
        if (!root.visible) return
        pose.pushPose()
        root.translateAndRotate(pose)
        if (!root.skipDraw) for (cube in root.cubes) {
            val matrix = pose.last().pose()
            val shape = if (sink.posesOnGpu && matrix.isFinite) shapes.cube(cube, mapping) else null
            if (shape != null) sink.place(shape, matrix, color)
            else cube.compile(pose.last(), mapping?.wrap(sink) ?: sink, light, overlay, color)
        }
        for (child in root.children.values) drawModel(child, pose, mapping, light, overlay, color)
        pose.popPose()
    }

    private fun flushPatterns() {
        val surface = patterned ?: return
        patterned = null
        val texture = if (surface.masks.isEmpty()) null else textures.registerComposite(surface.key(), surface::composite)
        val bottom = surface.base ?: surface.masks.first()
        val layer = if (surface.base != null) TriangleRecord.LAYER_SOLID else TriangleRecord.LAYER_CUTOUT
        select(if (texture != null) FeatureMaterial(texture, layer) else bottom.material)
        @Suppress("UNCHECKED_CAST") (surface.model as Model<Any>).setupAnim(surface.state)
        val pose = PoseStack().also { it.last().set(surface.pose) }
        drawModel(
            surface.model.root(), pose, if (texture != null) null else bottom.sprite, surface.light, surface.overlay,
            if (texture != null) -1 else bottom.tint,
        )
    }

    private val flames = object : FlameFeatureRenderer() {
        override fun getVertexBuilder(type: RenderType): VertexConsumer = select(type, blockLight = 1f, loose = true)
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
        override fun getVertexBuilder(type: RenderType): VertexConsumer = select(type)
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
            val translucent = vanilla.blockStateModelSet().get(state.blockState).hasMaterialFlag(TRANSLUCENT_BLOCK)
            glowing({ uvs, glow ->
                if (Emission.quadEmits(uvs, glow)) Emission.terrainQuadRadiance(uvs, glow, state.blockState) else 0f
            }) {
                LuminaRenderState.buildForRays {
                    movingBlocks.draw(MovingBlockFeatureRenderer.Submit(pose.last().pose(), state, 0, translucent))
                }
            }
        }

        override fun submitNameTag(
            pose: PoseStack, attachment: Vec3?, offset: Int, name: Component, seeThrough: Boolean, light: Int, camera: CameraRenderState,
        ) {
            if (attachment == null || isViewer || LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) return
            val glow = entityGlow
            floatingText = true; entityGlow = 0f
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
            floatingText = false; entityGlow = glow
        }

        override fun submitText(
            pose: PoseStack, x: Float, y: Float, text: FormattedCharSequence, dropShadow: Boolean, displayMode: Font.DisplayMode,
            light: Int, color: Int, backgroundColor: Int, outlineColor: Int,
        ) = texts.draw(
            TextFeatureRenderer.Submit(
                pose.last().pose(), displayMode, light,
                TextFeatureRenderer.Content.Text(x, y, text, dropShadow, color, backgroundColor, outlineColor),
            ),
        )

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
            select(material)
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

        private fun drawBlockModel(submit: ExtendedBlockModelSubmit) = glowing({ uvs, _ ->
            val sprite = blockSprites.find((uvs[0] + uvs[4]) / 2f, (uvs[1] + uvs[5]) / 2f)
            Emission.spriteRadiance(sprite, uvs, EmissiveSprites.exclusiveSpriteEmission(sprite))
        }) { blockModels.draw(submit) }

        private inline fun glowing(noinline radiance: (FloatArray, Int) -> Float, draw: () -> Unit) {
            sink.quadRadiance = radiance
            draw()
            sink.finish()
            sink.quadRadiance = null
        }

        override fun submitItem(
            pose: PoseStack, displayContext: ItemDisplayContext, light: Int, overlay: Int, outline: Int,
            tintLayers: IntArray, itemQuads: ItemQuads, foilType: ItemStackRenderState.FoilType,
        ) {
            if (placeItem(pose, tintLayers, itemQuads, foilType)) return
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
            pose: PoseStack, tintLayers: IntArray, quads: ItemQuads, foil: ItemStackRenderState.FoilType,
        ): Boolean {
            val matrix = pose.last().pose()
            val groups = shapes.item(quads)?.takeIf { matrix.isFinite } ?: return false
            if (groups.any { group -> material(group.renderType(foil)).let { it != null && !posesOnGpu(it, group.radiance) } }) return false
            for (group in groups) {
                val material = material(group.renderType(foil)) ?: continue
                select(material)
                sink.place(group.shape, matrix, tintLayers.getOrElse(group.tintIndex) { -1 })
            }
            return true
        }

        private fun posesOnGpu(material: FeatureMaterial, radiance: Float): Boolean {
            select(material, radiance)
            return sink.posesOnGpu
        }

        override fun submitCustomGeometry(
            pose: PoseStack, renderType: RenderType, renderer: SubmitNodeCollector.CustomGeometryRenderer,
        ) {
            val material = material(renderType) ?: return
            renderer.render(pose.last(), select(material, loose = true))
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger("lumina-capture")
        const val MATERIAL_TEXTURES = 2
        const val COLOR_TEXTURE = "Sampler0"
        const val ALPHA_CUTOUT = "ALPHA_CUTOUT"
        const val NAME_TAG_HEIGHT = 0.5
        const val NAME_TAG_SCALE = 0.025f
        const val NAME_TAG_BACKGROUND = 0.25f
        const val TRANSLUCENT_BLOCK = net.minecraft.client.resources.model.geometry.BakedQuad.FLAG_TRANSLUCENT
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

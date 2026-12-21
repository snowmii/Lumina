package me.snowmii.lumina.engine.accel.features

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import me.snowmii.lumina.LuminaRenderState
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.textures.CompositeTextureData
import me.snowmii.lumina.textures.PatchedTextureSpec
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.material.Emission
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.mixin.accessor.RenderSetupAccessor
import me.snowmii.lumina.mixin.accessor.RenderTypeAccessor
import me.snowmii.lumina.mixin.accessor.TextureBindingAccessor
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import net.minecraft.client.Minecraft
import net.minecraft.client.color.block.BlockColors
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.font.TextRenderable
import net.minecraft.client.model.Model
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.renderer.OrderedSubmitNodeCollector
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.SubmitNodeCollector
import net.minecraft.client.renderer.block.BlockQuadOutput
import net.minecraft.client.renderer.block.ModelBlockRenderer
import net.minecraft.client.renderer.block.MovingBlockRenderState
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.blockentity.BeaconRenderer
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.blockentity.state.SignRenderState
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.rendertype.RenderTypes
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.ModelBakery
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.client.resources.model.geometry.ItemQuads
import net.minecraft.core.Direction
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import net.minecraft.util.FormattedCharSequence
import net.minecraft.util.LightCoordsUtil
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Quaternionf
import java.util.IdentityHashMap
import org.slf4j.LoggerFactory

private const val NO_TEXTURE = -1
private val logger = LoggerFactory.getLogger("lumina-features")
private const val MAT_SKIP = 1
private const val MAT_CUTOUT = 1 shl 1
private const val MAT_SURFACE_OFFSET = 1 shl 2
private const val MAT_GRAYSCALE = 1 shl 3
private const val MAT_UNLIT = 1 shl 4
private const val MAT_TEXT_PIPELINE = 1 shl 5
private const val MAT_WRAP_V = 1 shl 6
private const val MAT_PORTAL = 1 shl 7

internal class FeatureCapture {
    private val directCollector = DirectSubmitCollector()
    private val pose = PoseStack()
    private val modelPose = PoseStack()
    private val quadInstance = QuadInstance()
    private val sink = DirectFeatureSink()
    private val patterns = FeaturePatternCapture(
        textureIndex = { captureMaterial(it).material?.textureIndex },
        compositeTexture = { key, build ->
            textures?.registerComposite(key) {
                val fn = build() ?: return@registerComposite null
                return@registerComposite {
                    val (dimensions, rgba) = fn()
                    CompositeTextureData(dimensions.first, dimensions.second, rgba)
                }
            }
        },
    )
    private lateinit var mc: Minecraft
    private lateinit var camera: Vec3
    private var textures: BindlessTextureRegistry? = null
    private var materialCacheTextures: BindlessTextureRegistry? = null
    private var materialCacheEpoch = -1L
    private var movingBlockRenderer: ModelBlockRenderer? = null
    private var movingBlockColors: BlockColors? = null
    private var movingBlockForceOpaque = false
    private var movingBlockForceTranslucent = false
    private var movingBlockState: BlockState? = null
    private val movingBlockOutput = BlockQuadOutput { x, y, z, quad, instance ->
        modelPose.pushPose()
        try {
            modelPose.translate(x, y, z)
            val layer = when {
                movingBlockForceTranslucent -> ChunkSectionLayer.TRANSLUCENT
                movingBlockForceOpaque -> ChunkSectionLayer.SOLID
                else -> quad.materialInfo().layer()
            }
            val rt = when (layer) {
                ChunkSectionLayer.SOLID -> RenderTypes.solidMovingBlock()
                ChunkSectionLayer.CUTOUT -> RenderTypes.cutoutMovingBlock()
                ChunkSectionLayer.TRANSLUCENT -> RenderTypes.translucentMovingBlock()
            }
            val blockEmission = Emission.bakedQuadRadiance(
                quad,
                Emission.blockSpriteEmission(movingBlockState, quad.materialInfo().sprite()),
                movingBlockState,
            )
            selectRenderType(rt, extraEmission = blockEmission).putBakedQuad(modelPose.last(), quad, instance)
        } finally {
            modelPose.popPose()
        }
    }
    private val resolvedMaterials = IdentityHashMap<RenderType, ResolvedCaptureMaterial>()
    private var lastRenderType: RenderType? = null
    private var lastConsumer: VertexConsumer = sink
    private var entityGlow = 0f
    private var ownerLight = 0f
    private var capturingViewer = false
    private var floatingGlyphs = false
    private var activeStream: DirectFeatureStream? = null
    private var activeParticleMaterial = 0
    private var particleOffsetX = 0f
    private var particleOffsetY = 0f
    private var particleOffsetZ = 0f
    private val particleCollector =
        QuadParticleRenderState.ParticleConsumer { x, y, z, qx, qy, qz, qw, scale, u0, u1, v0, v1, color, light ->
            if (ARGB.alpha(color) == 0) return@ParticleConsumer
            val stream = activeStream ?: return@ParticleConsumer
            val emission = Emission.diffuseGlow(Emission.normalizeSmoothBlockLight(light))
            stream.nonOpaque.appendParticle(
                x + particleOffsetX, y + particleOffsetY, z + particleOffsetZ, scale,
                qx, qy, qz, qw, u0, u1, v0, v1,
                activeParticleMaterial, ARGB.toABGR(color), TriangleRecord.packEmission(emission),
            )
        }
    private val leashMatrix = Matrix4f()
    private val glyphPose = Matrix4f()
    private var glyphLight = 0
    private var glyphDisplayMode = Font.DisplayMode.NORMAL
    private val glyphVisitor = object : Font.GlyphVisitor {
        override fun acceptRenderable(renderable: TextRenderable) {
            renderable.render(glyphPose, selectRenderType(renderable.renderType(glyphDisplayMode)), glyphLight, false)
        }
    }

    fun textureSize(index: Int): Int = textures?.packedSize(index) ?: 0
    fun takeCompositeMisses(): List<Any> = textures?.takeCompositeMisses() ?: emptyList()
    fun isCompositeReady(key: Any): Boolean = textures?.isCompositeReady(key) != false
    fun retireUnusedComposites(pinned: (Int) -> Boolean): IntArray = checkNotNull(textures).retireUnusedComposites(pinned)

    fun hasBlockEntityRenderer(entity: BlockEntity): Boolean {
        val renderer = mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(entity) ?: return false
        return !renderer.shouldRenderOffScreen() || renderer is BeaconRenderer<*>
    }

    fun blockEntityAnimationDistance(entity: BlockEntity): Int {
        val renderer = mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(entity) ?: return 0
        return if (renderer.shouldRenderOffScreen()) Int.MAX_VALUE else renderer.viewDistance
    }

    fun frame(mc: Minecraft, camera: Vec3, textures: BindlessTextureRegistry): FeatureCapture {
        this.mc = mc; this.camera = camera; this.textures = textures
        if (materialCacheTextures !== textures || materialCacheEpoch != textures.invalidationEpoch) {
            resolvedMaterials.clear()
            materialCacheTextures = textures
            materialCacheEpoch = textures.invalidationEpoch
        }
        return this
    }

    fun endFrame() {
        textures = null
        lastRenderType = null
    }

    fun beginWorld(stream: DirectFeatureStream) {
        activeStream = stream
        sink.beginOwner(stream)
        lastRenderType = null
        active.set(this)
    }

    fun endWorld() {
        try {
            flushPatterns()
            sink.flush()
        } finally {
            active.set(null)
            activeStream = null
            lastRenderType = null
            patterns.clear()
            sink.discardOwner()
        }
    }

    fun captureBlockEntity(entity: BlockEntity, offsetX: Int, offsetY: Int, offsetZ: Int) {
        if (entity.isRemoved || !entity.hasLevel() || !entity.type.isValid(entity.blockState)) return
        val renderer = mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(entity) ?: return
        if (renderer.shouldRenderOffScreen() && renderer !is BeaconRenderer<*>) return
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        val state = renderer.createRenderState()
        renderer.extractRenderState(entity, state, level.worldPartialTicks, camera, null)
        if (state is SignRenderState) state.drawOutline = true
        pose.setIdentity()
        if (offsetX != 0 || offsetY != 0 || offsetZ != 0) pose.translate(offsetX.toFloat(), offsetY.toFloat(), offsetZ.toFloat())
        ownerLight = Emission.levelFaceRadiance(entity.blockState.lightEmission)
        lastRenderType = null
        try {
            renderer.submit(state, pose, directCollector, level.cameraRenderState)
            flushPatterns()
            sink.flush()
        } finally {
            ownerLight = 0f
            lastRenderType = null
        }
    }

    fun captureEntity(
        entity: Entity, partialTicks: Float, originX: Int, originY: Int, originZ: Int, viewer: Boolean = false,
    ) {
        if (entity.isRemoved) return
        val dispatcher = mc.levelRenderer.entityRenderDispatcher()
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        val state = dispatcher.extractEntity(entity, partialTicks)
        entityGlow = maxOf(Emission.entitySelfEmission(dispatcher, entity, partialTicks), Emission.displayBrightness(state))
        capturingViewer = viewer
        lastRenderType = null
        pose.setIdentity()
        try {
            dispatcher.submit(
                state, level.cameraRenderState,
                state.x - originX, state.y - originY, state.z - originZ, pose, directCollector,
            )
            flushPatterns()
            sink.flush()
        } finally {
            entityGlow = 0f
            capturingViewer = false
            floatingGlyphs = false
            lastRenderType = null
        }
    }

    fun captureParticles(originX: Int, originY: Int, originZ: Int) {
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        if (level.particlesRenderState.particles.isEmpty()) return
        particleOffsetX = (camera.x - originX).toFloat()
        particleOffsetY = (camera.y - originY).toFloat()
        particleOffsetZ = (camera.z - originZ).toFloat()
        try {
            level.particlesRenderState.submit(directCollector, level.cameraRenderState)
        } finally {
            particleOffsetX = 0f
            particleOffsetY = 0f
            particleOffsetZ = 0f
        }
    }

    private fun flushPatterns() {
        if (!patterns.isEmpty) { patterns.emit(sink); patterns.clear() }
    }

    private fun setupOf(type: RenderType): RenderSetupAccessor {
        val setup: Any = (type as RenderTypeAccessor).`lumina$getState`()
        return setup as RenderSetupAccessor
    }

    private fun textureLocation(type: RenderType): Identifier? {
        val binding: Any = setupOf(type).`lumina$getTextures`()[COLOR_TEXTURE] ?: return null
        return (binding as TextureBindingAccessor).`lumina$getLocation`()
    }

    private fun captureMaterial(type: RenderType): ResolvedCaptureMaterial {
        resolvedMaterials[type]?.takeIf { it.view?.isClosed != true }?.let { return it }
        val pipeline = type.pipeline()
        val matFlags = pipelineFlags.getInt(pipeline) or if (setupOf(type).`lumina$usesLightmap`()) 0 else MAT_UNLIT
        val topology = type.primitiveTopology()
        val validTopo = topology == PrimitiveTopology.QUADS || topology == PrimitiveTopology.TRIANGLES ||
            topology == PrimitiveTopology.TRIANGLE_STRIP
        if (!validTopo) logger.info("Not tracing render type {}: {} primitives", type, topology)
        if (type.isOutline || matFlags and MAT_SKIP != 0 || !validTopo) {
            return skippedCapture.also { resolvedMaterials[type] = it }
        }
        val texture = if (matFlags and MAT_PORTAL != 0) null else textureLocation(type)
        val textureObject = texture?.let(mc.textureManager::getTexture)
        val view = textureObject?.textureView
        val tex = checkNotNull(textures)
        val index = when {
            view == null -> tex.whiteTextureIndex
            view.isClosed -> NO_TEXTURE.also {
                if (resolvedMaterials[type]?.view !== view) logger.warn("Not tracing {}: texture {} is closed", type, texture)
            }
            else -> tex.register(view, sidecarCount = FEATURE_MATERIAL_SIDECARS) {
                val task = PbrMaterialAtlases.prepareFeatureMaterialTask(mc.resourceManager, texture, textureObject)
                    ?: return@register null
                return@register {
                    val images = task()
                    if (images == null) null else listOf(
                        PatchedTextureSpec(images.width, images.height, images.normalAoClearArgb, images.normalAoPatches),
                        PatchedTextureSpec(images.width, images.height, images.materialClearArgb, images.materialPatches),
                    )
                }
            }
        }
        val blended = type.hasBlending()
        val unlit = matFlags and MAT_UNLIT != 0
        val translucent = blended && !unlit && matFlags and MAT_CUTOUT == 0
        val cutout = !translucent && (matFlags and MAT_CUTOUT != 0 || blended || pipeline.shaderDefines.values().containsKey(ALPHA_CUTOUT))
        val base = if (index == NO_TEXTURE) null else FeatureMaterial(
            index, cutout = cutout, grayscale = matFlags and MAT_GRAYSCALE != 0,
            translucent = translucent, materialTextures = tex.hasSidecarTextures(index),
        )
        val alphaBase = base?.copy(flags = TerrainLayout.VERTEX_ALPHA_FLAG)
        return ResolvedCaptureMaterial(
            view, base, alphaBase,
            base?.copy(directRadiance = true), alphaBase?.copy(directRadiance = true),
            topology, matFlags,
        ).also { resolvedMaterials[type] = it }
    }

    private fun selectRenderType(type: RenderType, extraEmission: Float = 0f): VertexConsumer =
        if (extraEmission == 0f && type === lastRenderType) lastConsumer
        else selectResolved(type, captureMaterial(type), extraEmission)

    private fun selectResolved(
        type: RenderType, resolved: ResolvedCaptureMaterial, extraEmission: Float = 0f,
    ): VertexConsumer {
        val matFlags = resolved.flags
        val text = !floatingGlyphs && matFlags and MAT_TEXT_PIPELINE != 0
        val light = sourceLight(matFlags, extraEmission)
        val emission = if (light > 0f) light else glow(matFlags)
        val direct = light == 0f && (emission > 0f || text)
        val consumer = sink.select(
            material = if (direct) resolved.directMaterial else resolved.material,
            alphaMaterial = if (direct) resolved.directAlphaMaterial else resolved.alphaMaterial,
            surfaceOffset = matFlags and MAT_SURFACE_OFFSET != 0,
            emissionLevel = emission,
            topology = resolved.topology,
            wrapV = matFlags and MAT_WRAP_V != 0,
            emissiveOnFullBright = text,
            defaultTint = if (matFlags and MAT_PORTAL != 0) portalTint else -1,
        )
        lastRenderType = type.takeIf {
            extraEmission == 0f && resolved.topology == PrimitiveTopology.QUADS && resolved.view?.isClosed != true
        }
        lastConsumer = consumer
        return consumer
    }

    private fun sourceLight(flags: Int, blockLight: Float): Float =
        maxOf(blockLight, if (flags and MAT_UNLIT != 0) ownerLight else 0f)

    private fun glow(flags: Int): Float = Emission.diffuseGlow(maxOf(if (flags and MAT_UNLIT != 0) 1f else 0f, entityGlow))

    private fun emitItemDirect(
        pose: PoseStack.Pose, light: Int, overlay: Int, tintLayers: IntArray,
        itemQuads: ItemQuads, foilType: ItemStackRenderState.FoilType,
    ) {
        val groups = FeatureShapes.item(itemQuads)
        if (groups != null && placeItem(pose.pose(), groups, foilType, tintLayers)) return
        quadInstance.setLightCoords(light); quadInstance.setOverlayCoords(overlay)
        for (quad in itemQuads.all()) {
            val info = quad.materialInfo()
            val rt = when (foilType) {
                ItemStackRenderState.FoilType.NONE -> info.itemRenderType()
                ItemStackRenderState.FoilType.STANDARD -> info.itemGlintRenderType()
                ItemStackRenderState.FoilType.SPECIAL -> info.itemGlintSpecialRenderType()
            }
            quadInstance.setColor(if (info.isTinted) tintLayers.getOrElse(info.tintIndex()) { -1 } else -1)
            selectRenderType(rt).putBakedQuad(pose, quad, quadInstance)
        }
    }

    /** Places every quad group of an item for the GPU to pose, or nothing when one group cannot be posed. */
    private fun placeItem(
        matrix: Matrix4fc, groups: List<ItemShapeGroup>, foil: ItemStackRenderState.FoilType, tintLayers: IntArray,
    ): Boolean {
        if (!FeatureShapes.isAffine(matrix)) return false
        fun resolveMaterial(resolved: ResolvedCaptureMaterial, color: Int, direct: Boolean): FeatureMaterial? {
            val opaque = ARGB.alpha(color) == CHANNEL_MAX
            return if (direct) {
                if (opaque) resolved.directMaterial else resolved.directAlphaMaterial ?: resolved.directMaterial
            } else {
                if (opaque) resolved.material else resolved.alphaMaterial ?: resolved.material
            }
        }
        if (groups.size == 1) {
            val group = groups[0]
            val resolved = captureMaterial(group.renderType(foil))
            val color = tintLayers.getOrElse(group.tintIndex) { -1 }
            val light = sourceLight(resolved.flags, group.radiance)
            val emission = if (light > 0f) light else glow(resolved.flags)
            val material = resolveMaterial(resolved, color, light == 0f && emission > 0f) ?: return true
            if (resolved.topology != PrimitiveTopology.QUADS ||
                resolved.flags and (MAT_SURFACE_OFFSET or MAT_WRAP_V or MAT_GRAYSCALE or MAT_TEXT_PIPELINE) != 0 ||
                !FeatureShapes.posesAs(material, emission)
            ) return false
            sink.placeShape(group.shape, matrix, material, color, emission)
            return true
        }
        for (pass in 0..1) for (group in groups) {
            val resolved = captureMaterial(group.renderType(foil))
            val color = tintLayers.getOrElse(group.tintIndex) { -1 }
            val light = sourceLight(resolved.flags, group.radiance)
            val emission = if (light > 0f) light else glow(resolved.flags)
            val material = resolveMaterial(resolved, color, light == 0f && emission > 0f) ?: continue
            if (pass == 0) {
                if (resolved.topology != PrimitiveTopology.QUADS ||
                    resolved.flags and (MAT_SURFACE_OFFSET or MAT_WRAP_V or MAT_GRAYSCALE or MAT_TEXT_PIPELINE) != 0 ||
                    !FeatureShapes.posesAs(material, emission)
                ) return false
            } else {
                sink.placeShape(group.shape, matrix, material, color, emission)
            }
        }
        return true
    }

    private fun emitBlockModelDirect(
        pose: PoseStack.Pose, renderType: RenderType, parts: List<BlockStateModelPart>,
        tintLayers: IntArray, light: Int, overlay: Int,
    ) {
        val resolved = captureMaterial(renderType)
        if (resolved.material == null) return
        val target = selectResolved(renderType, resolved)
        quadInstance.setLightCoords(light); quadInstance.setOverlayCoords(overlay)
        for (part in parts) {
            for (dir in Direction.entries) emitBakedQuads(pose, part.getQuads(dir), tintLayers, target)
            emitBakedQuads(pose, part.getQuads(null), tintLayers, target)
        }
    }

    private fun emitBakedQuads(pose: PoseStack.Pose, quads: List<BakedQuad>, tintLayers: IntArray, consumer: VertexConsumer) {
        for (quad in quads) {
            quadInstance.setColor(tintLayers.getOrElse(quad.materialInfo().tintIndex()) { -1 })
            consumer.putBakedQuad(pose, quad, quadInstance)
        }
    }

    private fun emitMovingBlockDirect(pose: PoseStack, state: MovingBlockRenderState, outline: Int) {
        if (outline != 0) return
        val options = mc.gameRenderer.gameRenderState().optionsRenderState
        val colors = mc.blockColors
        val renderer = movingBlockRenderer?.takeIf { movingBlockColors === colors }
            ?: ModelBlockRenderer(false, false, colors).also { movingBlockRenderer = it; movingBlockColors = colors }
        val blockState = state.blockState
        val model = mc.modelManager.blockStateModelSet.get(blockState)
        movingBlockForceOpaque = ModelBlockRenderer.forceOpaque(options.cutoutLeaves, blockState)
        movingBlockForceTranslucent = model.hasMaterialFlag(BakedQuad.FLAG_TRANSLUCENT)
        movingBlockState = blockState
        modelPose.setIdentity(); modelPose.mulPose(pose.last().pose())
        try {
            LuminaRenderState.buildForRays {
                renderer.tesselateBlock(movingBlockOutput, 0f, 0f, 0f, state, state.blockPos, blockState, model, blockState.getSeed(state.randomSeedPos))
            }
        } finally {
            movingBlockState = null
        }
    }

    private fun emitTextDirect(
        pose: PoseStack, x: Float, y: Float, text: FormattedCharSequence, dropShadow: Boolean,
        displayMode: Font.DisplayMode, light: Int, color: Int, backgroundColor: Int, outlineColor: Int,
    ) {
        glyphPose.set(pose.last().pose()); glyphLight = light
        if (outlineColor == 0) {
            glyphDisplayMode = displayMode
            mc.font.prepareText(text, x, y, color, dropShadow, false, backgroundColor).visit(glyphVisitor)
        } else {
            glyphDisplayMode = Font.DisplayMode.NORMAL
            mc.font.prepare8xTextOutline(text, x, y, outlineColor).visit(glyphVisitor)
            glyphDisplayMode = Font.DisplayMode.POLYGON_OFFSET
            mc.font.prepareText(text, x, y, color, false, false, 0).visit(glyphVisitor)
        }
    }

    private inner class DirectSubmitCollector : SubmitNodeCollector {
        override fun order(order: Int): OrderedSubmitNodeCollector = this
        override fun submitShadow(pose: PoseStack, radius: Float, pieces: List<EntityRenderState.ShadowPiece>) = Unit
        override fun submitShapeOutline(pose: PoseStack, shape: VoxelShape, renderType: RenderType, color: Int, width: Float, occluded: Boolean) = Unit
        override fun submitGizmoPrimitives(group: DrawableGizmoPrimitives.Group, camera: CameraRenderState, onTop: Boolean) = Unit
        override fun <S : Any> submitCrumblingOverlay(model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType, light: Int, overlay: Int, tint: Int, crumbling: ModelFeatureRenderer.CrumblingOverlay) = Unit
        override fun submitBreakingBlockModel(pose: PoseStack, parts: List<BlockStateModelPart>, progress: Int, translucent: Boolean) = Unit
        override fun submitFlame(pose: PoseStack, state: EntityRenderState, rotation: Quaternionf) =
            emitFlameDirect(pose, state, rotation)
        override fun submitLeash(pose: PoseStack, leash: EntityRenderState.LeashState) =
            emitLeashDirect(pose, leash)
        override fun submitMovingBlock(pose: PoseStack, state: MovingBlockRenderState, outline: Int) = emitMovingBlockDirect(pose, state, outline)
        override fun submitNameTag(
            pose: PoseStack, attachment: Vec3?, offset: Int, name: Component, seeThrough: Boolean, light: Int, camera: CameraRenderState,
        ) {
            if (capturingViewer || LuminaConfig.floatingTextMode != FloatingTextMode.RAYTRACED || attachment == null) return
            val prevFloating = floatingGlyphs; val prevGlow = entityGlow
            floatingGlyphs = true; entityGlow = 0f; lastRenderType = null
            pose.pushPose()
            try {
                pose.translate(attachment.x, attachment.y + NAMETAG_Y_OFFSET, attachment.z)
                pose.last().rotate(camera.orientation)
                pose.scale(NAMETAG_SCALE, -NAMETAG_SCALE, NAMETAG_SCALE)
                val x = -mc.font.width(name) / 2f
                val bgAlpha = mc.gameRenderer.gameRenderState().optionsRenderState.getBackgroundOpacity(NAMETAG_BACKGROUND_OPACITY)
                val bgColor = ARGB.color(bgAlpha, NAMETAG_BACKGROUND_RGB)
                val textColor = if (seeThrough) -1 else ARGB.color(maxOf((bgAlpha + 0.75f) * 0.5f, 0.5f), -1)
                val textLight = if (seeThrough) LightCoordsUtil.lightCoordsWithEmission(light, 2) else light
                emitTextDirect(pose, x, offset.toFloat(), name.visualOrderText, false, Font.DisplayMode.NORMAL, textLight, textColor, bgColor, 0)
            } finally {
                pose.popPose()
                floatingGlyphs = prevFloating; entityGlow = prevGlow; lastRenderType = null
            }
        }

        override fun submitText(
            pose: PoseStack, x: Float, y: Float, text: FormattedCharSequence, dropShadow: Boolean,
            displayMode: Font.DisplayMode, light: Int, color: Int, backgroundColor: Int, outlineColor: Int,
        ) = emitTextDirect(pose, x, y, text, dropShadow, displayMode, light, color, backgroundColor, outlineColor)

        override fun submitTextBackground(
            pose: PoseStack, x0: Float, y0: Float, x1: Float, y1: Float, color: Int, displayMode: Font.DisplayMode, light: Int,
        ) {
            glyphPose.set(pose.last().pose()); glyphLight = light; glyphDisplayMode = displayMode
            glyphVisitor.acceptRenderable(mc.font.prepareBackground(x0, y0, x1, y1, color))
        }

        override fun <S : Any> submitModel(
            model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType,
            light: Int, overlay: Int, tint: Int, uvMapping: UvMapping?, outline: Int,
        ) {
            if (patterns.collect(model, state, pose.last(), renderType, light, overlay, tint, uvMapping)) return
            val resolved = captureMaterial(renderType)
            if (resolved.material == null) return
            val consumer = selectResolved(renderType, resolved)
            sink.flush()
            modelPose.last().set(pose.last())
            model.setupAnim(state)
            model.renderToBuffer(modelPose, uvMapping?.wrap(consumer) ?: consumer, light, overlay, tint)
        }

        override fun submitItem(
            pose: PoseStack, displayContext: ItemDisplayContext, light: Int, overlay: Int, outline: Int,
            tintLayers: IntArray, itemQuads: ItemQuads, foilType: ItemStackRenderState.FoilType,
        ) { if (outline == 0) emitItemDirect(pose.last(), light, overlay, tintLayers, itemQuads, foilType) }

        override fun submitBlockModel(
            pose: PoseStack, renderType: RenderType, parts: List<BlockStateModelPart>,
            tintLayers: IntArray, light: Int, overlay: Int, outline: Int,
        ) { if (outline == 0) emitBlockModelDirect(pose.last(), renderType, parts, tintLayers, light, overlay) }

        override fun submitCustomGeometry(pose: PoseStack, renderType: RenderType, renderer: SubmitNodeCollector.CustomGeometryRenderer) {
            val resolved = captureMaterial(renderType)
            if (resolved.material == null) return
            val consumer = selectResolved(renderType, resolved)
            sink.flush()
            renderer.render(pose.last(), consumer)
        }

        override fun submitQuadParticleGroup(particles: QuadParticleRenderState) {
            val stream = activeStream ?: return
            val textures = checkNotNull(textures)
            val reader = particles as ParticleLayerReader
            lastRenderType = null
            for (layer in particles.layers()) {
                val view = mc.textureManager.getTexture(layer.textureAtlasLocation()).textureView
                if (view.isClosed) continue
                val texIndex = textures.register(view)
                stream.textureIndices.add(texIndex)
                activeParticleMaterial = TriangleRecord.featureMaterialBits(
                    texIndex,
                    TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG or TerrainLayout.DIRECT_RADIANCE_FLAG,
                )
                reader.`lumina$forEachParticle`(layer, particleCollector)
            }
        }
    }

    private fun emitFlameDirect(pose: PoseStack, state: EntityRenderState, rotation: Quaternionf) {
        val consumer = selectRenderType(RenderTypes.entityCutoutCull(TextureAtlas.LOCATION_BLOCKS), extraEmission = 1f)
        val fire0 = mc.atlasManager.get(ModelBakery.FIRE_0)
        val fire1 = mc.atlasManager.get(ModelBakery.FIRE_1)
        val flamePose = modelPose.last()
        flamePose.set(pose.last())
        val scale = state.boundingBoxWidth * FLAME_SCALE
        flamePose.scale(scale, scale, scale)
        var halfWidth = FLAME_HALF_WIDTH
        var remainingHeight = state.boundingBoxHeight / scale
        var yOffset = 0f
        flamePose.rotate(rotation)
        flamePose.translate(0f, 0f, FLAME_BASE_Z - remainingHeight.toInt() * FLAME_Z_PER_HEIGHT)
        var zOffset = 0f
        var layer = 0
        val matrix = flamePose.pose()
        while (remainingHeight > 0f) {
            val sprite = if (layer % 2 == 0) fire0 else fire1
            var u0 = sprite.u0; val v0 = sprite.v0; var u1 = sprite.u1; val v1 = sprite.v1
            if (layer / 2 % 2 == 0) { val swap = u1; u1 = u0; u0 = swap }
            consumer.addVertex(matrix, -halfWidth, -yOffset, zOffset).setColor(-1).setUv(u1, v1)
            consumer.addVertex(matrix, halfWidth, -yOffset, zOffset).setColor(-1).setUv(u0, v1)
            consumer.addVertex(matrix, halfWidth, FLAME_SCALE - yOffset, zOffset).setColor(-1).setUv(u0, v0)
            consumer.addVertex(matrix, -halfWidth, FLAME_SCALE - yOffset, zOffset).setColor(-1).setUv(u1, v0)
            remainingHeight -= FLAME_STEP_Y; yOffset -= FLAME_STEP_Y
            halfWidth *= FLAME_WIDTH_DECAY; zOffset -= FLAME_STEP_Z; layer++
        }
    }

    private fun emitLeashDirect(pose: PoseStack, leash: EntityRenderState.LeashState) {
        val consumer = selectRenderType(RenderTypes.leash())
        sink.flush()
        val dx = (leash.end.x - leash.start.x).toFloat()
        val dy = (leash.end.y - leash.start.y).toFloat()
        val dz = (leash.end.z - leash.start.z).toFloat()
        val scale = Mth.invSqrt(dx * dx + dz * dz) * LEASH_WIDTH / 2f
        val ox = dz * scale; val oz = dx * scale
        leashMatrix.set(pose.last().pose()).translate(leash.offset.x.toFloat(), leash.offset.y.toFloat(), leash.offset.z.toFloat())
        for (step in 0..LEASH_STEPS) emitLeashVertexPair(consumer, leashMatrix, dx, dy, dz, LEASH_WIDTH, ox, oz, step, false, leash)
        for (step in LEASH_STEPS downTo 0) emitLeashVertexPair(consumer, leashMatrix, dx, dy, dz, 0f, ox, oz, step, true, leash)
        sink.flush()
    }

    private fun emitLeashVertexPair(
        consumer: VertexConsumer, matrix: Matrix4f, dx: Float, dy: Float, dz: Float,
        yShift: Float, ox: Float, oz: Float, step: Int, reverse: Boolean, leash: EntityRenderState.LeashState,
    ) {
        val t = step / LEASH_STEPS.toFloat()
        val shade = if (step % 2 == (if (reverse) 1 else 0)) LEASH_DARK_SHADE else 1f
        val r = LEASH_BASE_R * shade; val g = LEASH_BASE_G * shade; val b = LEASH_BASE_B * shade
        val x = dx * t
        val y = if (leash.slack) { if (dy > 0f) dy * t * t else dy - dy * (1f - t) * (1f - t) } else dy * t
        val z = dz * t
        consumer.addVertex(matrix, x - ox, y + yShift, z + oz).setColor(r, g, b, 1f)
        consumer.addVertex(matrix, x + ox, y + LEASH_WIDTH - yShift, z - oz).setColor(r, g, b, 1f)
    }

    private class ResolvedCaptureMaterial(
        val view: GpuTextureView?,
        val material: FeatureMaterial?,
        val alphaMaterial: FeatureMaterial?,
        val directMaterial: FeatureMaterial?,
        val directAlphaMaterial: FeatureMaterial?,
        val topology: PrimitiveTopology,
        val flags: Int,
    )

    companion object {
        private const val FEATURE_MATERIAL_SIDECARS = 2
        private const val COLOR_TEXTURE = "Sampler0"
        private const val ALPHA_CUTOUT = "ALPHA_CUTOUT"
        private const val FLAME_SCALE = 1.4f
        private const val FLAME_HALF_WIDTH = 0.5f
        private const val FLAME_BASE_Z = 0.3f
        private const val FLAME_Z_PER_HEIGHT = 0.02f
        private const val FLAME_STEP_Y = 0.45f
        private const val FLAME_WIDTH_DECAY = 0.9f
        private const val FLAME_STEP_Z = 0.03f
        private const val LEASH_STEPS = 24
        private const val LEASH_WIDTH = 0.025f
        private const val LEASH_DARK_SHADE = 0.7f
        private const val LEASH_BASE_R = 0.5f
        private const val LEASH_BASE_G = 0.4f
        private const val LEASH_BASE_B = 0.3f
        private const val NAMETAG_Y_OFFSET = 0.5
        private const val NAMETAG_SCALE = 0.025f
        private const val NAMETAG_BACKGROUND_OPACITY = 0.25f
        private const val NAMETAG_BACKGROUND_RGB = 0
        private val portalTint = ARGB.colorFromFloat(1f, 0.022087f, 0.098399f, 0.110818f)
        private val skippedCapture = ResolvedCaptureMaterial(null, null, null, null, null, PrimitiveTopology.QUADS, MAT_SKIP)
        private val pipelineFlags = Reference2IntOpenHashMap<RenderPipeline>().apply {
            defaultReturnValue(0)
            put(RenderPipelines.GLINT, MAT_SKIP); put(RenderPipelines.WATER_MASK, MAT_SKIP); put(RenderPipelines.OIT_WATER_MASK, MAT_SKIP)
            put(RenderPipelines.BANNER_PATTERN, MAT_CUTOUT)
            put(RenderPipelines.TEXT, MAT_TEXT_PIPELINE); put(RenderPipelines.TEXT_SEE_THROUGH, MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_POLYGON_OFFSET, MAT_SURFACE_OFFSET or MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_GRAYSCALE, MAT_GRAYSCALE or MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_GRAYSCALE_SEE_THROUGH, MAT_GRAYSCALE or MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_GRAYSCALE_POLYGON_OFFSET, MAT_SURFACE_OFFSET or MAT_GRAYSCALE or MAT_TEXT_PIPELINE)
            put(RenderPipelines.END_PORTAL, MAT_PORTAL); put(RenderPipelines.END_GATEWAY, MAT_PORTAL)
            put(RenderPipelines.BEACON_BEAM_OPAQUE, MAT_WRAP_V)
            put(RenderPipelines.BEACON_BEAM_TRANSLUCENT, MAT_WRAP_V)
            put(RenderPipelines.END_CRYSTAL_BEAM, MAT_WRAP_V)
        }
        private val active = ThreadLocal<FeatureCapture>()

        @JvmStatic
        fun placeModelCube(cube: ModelPart.Cube, pose: PoseStack.Pose, sink: DirectFeatureSink, mapping: UvMapping?, light: Int, color: Int): Boolean =
            active.get()?.sink === sink && sink.placeCube(cube, pose.pose(), light, color, mapping)

    }
}

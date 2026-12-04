package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.material.EmissiveSprites
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import me.snowmii.lumina.mixin.accessor.RenderSetupAccessor
import me.snowmii.lumina.mixin.accessor.RenderTypeAccessor
import me.snowmii.lumina.mixin.accessor.TextureBindingAccessor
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
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.blockentity.state.DecoratedPotRenderState
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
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
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Quaternionf
import java.util.IdentityHashMap
import kotlin.math.PI

private const val NO_TEXTURE = -1

private const val MAT_SKIP = 1
private const val MAT_CUTOUT = 1 shl 1
private const val MAT_SURFACE_OFFSET = 1 shl 2
private const val MAT_GRAYSCALE = 1 shl 3
private const val MAT_EMISSIVE = 1 shl 4
private const val MAT_TEXT_PIPELINE = 1 shl 5
private const val MAT_WRAP_V = 1 shl 6
private const val MAT_PORTAL = 1 shl 7
private const val MAX_LIGHT_LEVEL = 15f
private const val DIFFUSE_RADIANCE_DIVISOR = MAX_LIGHT_LEVEL * PI.toFloat()
private const val VANILLA_BE_RENDERER_PACKAGE = "net.minecraft.client.renderer.blockentity."

enum class EntityCaptureRole { SKIP, OVERLAY_ONLY, RAYTRACE }

internal fun classifyFloatingEntity(
    isTextDisplay: Boolean,
    isInvisibleEmptyArmorStand: Boolean,
    hasVisibleName: Boolean,
    mode: FloatingTextMode,
): EntityCaptureRole = when {
    isTextDisplay -> if (mode == FloatingTextMode.RAYTRACED) EntityCaptureRole.RAYTRACE else EntityCaptureRole.OVERLAY_ONLY
    isInvisibleEmptyArmorStand -> when {
        !hasVisibleName -> EntityCaptureRole.SKIP
        mode == FloatingTextMode.RAYTRACED -> EntityCaptureRole.RAYTRACE
        else -> EntityCaptureRole.OVERLAY_ONLY
    }
    else -> EntityCaptureRole.RAYTRACE
}

internal fun displayBrightnessEmission(state: EntityRenderState): Float {
    if (state !is DisplayEntityRenderState) return 0f
    val override = state.renderState?.brightnessOverride() ?: -1
    if (override == -1) return 0f
    return maxOf(LightCoordsUtil.block(override), LightCoordsUtil.sky(override)) / DIFFUSE_RADIANCE_DIVISOR
}

internal class FeatureCapture {
    private val directCollector = DirectSubmitCollector()
    private val pose = PoseStack()
    private val modelPose = PoseStack()
    private val leashMatrix = Matrix4f()
    private val quadInstance = QuadInstance()
    private val sink = DirectFeatureSink()
    private var capturingViewer = false
    private var capturingModelGroup = false
    private val patterns = FeaturePatternCapture(
        textureIndex = { captureMaterial(it).material?.textureIndex },
        compositeTexture = { key, build -> textures?.registerComposite(key, build) },
    )
    private lateinit var mc: Minecraft
    private lateinit var camera: Vec3
    private var textures: TracerTextureArray? = null
    private var materialCacheTextures: TracerTextureArray? = null
    private var materialCacheEpoch = -1L
    private var movingBlockRenderer: ModelBlockRenderer? = null
    private var movingBlockColors: BlockColors? = null
    private val resolvedItemGroups = ArrayList<ResolvedCaptureMaterial>(4)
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
            val renderType = when (layer) {
                ChunkSectionLayer.SOLID -> RenderTypes.solidMovingBlock()
                ChunkSectionLayer.CUTOUT -> RenderTypes.cutoutMovingBlock()
                ChunkSectionLayer.TRANSLUCENT -> RenderTypes.translucentMovingBlock()
            }
            val state = movingBlockState
            val blockEmission = if (state != null && state.lightEmission > 0 &&
                EmissiveSprites.isEmissive(state, quad.materialInfo().sprite())
            ) {
                state.lightEmission / MAX_LIGHT_LEVEL
            } else {
                0f
            }
            selectRenderType(renderType, extraEmission = blockEmission).putBakedQuad(modelPose.last(), quad, instance)
        } finally {
            modelPose.popPose()
        }
    }
    private val resolvedMaterials = IdentityHashMap<RenderType, ResolvedCaptureMaterial>()
    private val blockEntityStates = IdentityHashMap<BlockEntityRenderer<*, *>, BlockEntityRenderState>()
    private var lastRenderType: RenderType? = null
    private var lastConsumer: VertexConsumer = sink
    var floatingTextMode = FloatingTextMode.RASTERIZED
        private set
    private var floatingGlyphs = false
    private var displayEmission = 0f
    private var entityEmission = 0f
    private var activeParticleMaterial = 0
    private var particleOffsetX = 0f
    private var particleOffsetY = 0f
    private var particleOffsetZ = 0f
    private val particleCollector = QuadParticleRenderState.ParticleConsumer {
        x, y, z, qx, qy, qz, qw, scale, u0, u1, v0, v1, color, light ->
        sink.addParticle(
            x + particleOffsetX, y + particleOffsetY, z + particleOffsetZ,
            scale, qx, qy, qz, qw, u0, u1, v0, v1, activeParticleMaterial, color,
            SelfEmissionProbe.particleEmissionFromZeroAmbientLight(light),
        )
    }
    private val glyphPose = Matrix4f()
    private var glyphLight = 0
    private var glyphDisplayMode = Font.DisplayMode.NORMAL
    private val glyphVisitor = object : Font.GlyphVisitor {
        override fun acceptRenderable(renderable: TextRenderable) {
            val consumer = selectRenderType(renderable.renderType(glyphDisplayMode))
            renderable.render(glyphPose, consumer, glyphLight, false)
        }
    }

    val viewerEntity: Entity? get() = mc.gameRenderer.mainCamera().takeUnless { it.isDetached }?.entity()
    val viewerRenderState: EntityRenderState? get() = extractedViewerState

    fun textureSize(index: Int): Int = textures?.packedSize(index) ?: 0

    fun frame(mc: Minecraft, camera: Vec3, textures: TracerTextureArray): FeatureCapture {
        this.mc = mc
        this.camera = camera
        this.textures = textures
        if (materialCacheTextures !== textures || materialCacheEpoch != textures.invalidationEpoch) {
            resolvedMaterials.clear()
            blockEntityStates.clear()
            materialCacheTextures = textures
            materialCacheEpoch = textures.invalidationEpoch
        }
        floatingTextMode = LuminaConfig.floatingTextMode
        return this
    }

    internal inline fun forEachWorldEntity(visit: (EntityRenderState) -> Unit) {
        for (index in 0 until worldEntities.size) visit(worldEntities[index])
    }

    fun retireUnusedComposites(): IntArray = checkNotNull(textures).retireUnusedComposites()

    fun endFrame() {
        textures = null
        clearLastConsumer()
        worldEntities.clear()
        entitySelfEmissions.clear()
        extractedViewer = null
        extractedViewerState = null
    }

    fun beginWorld(stream: DirectFeatureStream, poses: GpuPoseStream) {
        sink.beginOwner(stream, stream.originX, stream.originY, stream.originZ, poses)
        clearLastConsumer()
        floatingGlyphs = false
        displayEmission = 0f
        entityEmission = 0f
        capturingViewer = false
        active.set(this)
    }

    fun endWorld() {
        try {
            flushPatterns()
            sink.endOwner()
        } finally {
            cleanupSession()
        }
    }

    private fun acquireBlockEntityState(
        renderer: BlockEntityRenderer<BlockEntity, BlockEntityRenderState>,
    ): BlockEntityRenderState {
        if (!renderer.javaClass.name.startsWith(VANILLA_BE_RENDERER_PACKAGE)) return renderer.createRenderState()
        val state = blockEntityStates.getOrPut(renderer) { renderer.createRenderState() }
        if (state is DecoratedPotRenderState) {
            state.wobbleStyle = null
            state.wobbleProgress = 0f
        }
        return state
    }

    fun captureBlockEntity(entity: BlockEntity, originX: Int, originY: Int, originZ: Int) {
        if (entity.isRemoved || !entity.hasLevel() || !entity.type.isValid(entity.blockState)) return
        val renderer = mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(entity) ?: return
        if ((renderer.shouldRenderOffScreen() && renderer !is BeaconRenderer<*>) || !renderer.shouldRender(entity, camera)) return
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        val renderState = acquireBlockEntityState(renderer)
        renderer.extractRenderState(entity, renderState, level.worldPartialTicks, camera, null)
        pose.setIdentity()
        val pos = entity.blockPos
        pose.translate((pos.x - originX).toFloat(), (pos.y - originY).toFloat(), (pos.z - originZ).toFloat())
        renderer.submit(renderState, pose, directCollector, level.cameraRenderState)
    }

    fun captureWorldEntity(renderState: EntityRenderState, originX: Int, originY: Int, originZ: Int) {
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        val isText = renderState is TextDisplayEntityRenderState
        val emission = displayBrightnessEmission(renderState)
        val selfEmission = entitySelfEmissions[renderState] ?: 0f
        if (isText != floatingGlyphs || emission != displayEmission || selfEmission != entityEmission) {
            floatingGlyphs = isText
            displayEmission = emission
            entityEmission = selfEmission
            clearLastConsumer()
        }
        pose.setIdentity()
        try {
            mc.levelRenderer.entityRenderDispatcher().submit(
                renderState, level.cameraRenderState,
                renderState.x - originX, renderState.y - originY, renderState.z - originZ, pose, directCollector,
            )
        } finally {
            if (floatingGlyphs || displayEmission != 0f || entityEmission != 0f) {
                floatingGlyphs = false
                displayEmission = 0f
                entityEmission = 0f
                clearLastConsumer()
            }
        }
    }

    fun captureViewer(
        renderState: EntityRenderState, originX: Int, originY: Int, originZ: Int,
        body: DirectFeatureStream,
    ) {
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        sink.beginOwner(body, originX, originY, originZ)
        clearLastConsumer()
        floatingGlyphs = renderState is TextDisplayEntityRenderState
        displayEmission = displayBrightnessEmission(renderState)
        entityEmission = entitySelfEmissions[renderState] ?: 0f
        capturingViewer = true
        active.set(this)
        pose.setIdentity()
        try {
            mc.levelRenderer.entityRenderDispatcher().submit(
                renderState, level.cameraRenderState,
                renderState.x - originX, renderState.y - originY, renderState.z - originZ, pose, directCollector,
            )
            flushPatterns()
            sink.endOwner()
        } finally {
            cleanupSession()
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
        if (!patterns.isEmpty) {
            patterns.emit(sink)
            patterns.clear()
        }
    }

    private fun cleanupSession() {
        active.set(null)
        floatingGlyphs = false
        displayEmission = 0f
        entityEmission = 0f
        capturingViewer = false
        clearLastConsumer()
        patterns.clear()
        sink.discardOwner()
    }

    private fun textureLocation(type: RenderType): Identifier? {
        val setup: Any = (type as RenderTypeAccessor).`lumina$getState`()
        val binding: Any = (setup as RenderSetupAccessor).`lumina$getTextures`()[COLOR_TEXTURE]
            ?: return null
        return (binding as TextureBindingAccessor).`lumina$getLocation`()
    }

    private fun captureMaterial(type: RenderType): ResolvedCaptureMaterial {
        val cached = resolvedMaterials[type]
        if (cached != null && cached.view?.isClosed != true) return cached
        return resolveMaterial(type).also { resolvedMaterials[type] = it }
    }

    private fun resolveMaterial(type: RenderType): ResolvedCaptureMaterial {
        val pipeline = type.pipeline()
        val matFlags = pipelineFlags.getInt(pipeline)
        val topology = type.primitiveTopology()
        if (type.isOutline || matFlags and MAT_SKIP != 0 || !captureTopology(topology)) {
            return skippedCapture
        }
        val portal = matFlags and MAT_PORTAL != 0
        val texture = if (portal) null else textureLocation(type)
        val textureObject = texture?.let(mc.textureManager::getTexture)
        val view = textureObject?.textureView
        val textures = checkNotNull(textures)
        val index = when {
            view == null -> TracerTextureArray.WHITE_TEXTURE_INDEX
            view.isClosed -> NO_TEXTURE
            else -> textures.register(view) {
                PbrMaterialAtlases.featureMaterialImages(mc.resourceManager, texture, textureObject)
            }
        }
        val guardianBeam = texture == guardianBeamTexture
        val blended = type.hasBlending()
        val emissive = matFlags and MAT_EMISSIVE != 0 || guardianBeam
        val translucent = blended && !emissive && matFlags and MAT_CUTOUT == 0
        val cutout = !translucent && (matFlags and MAT_CUTOUT != 0 || blended ||
            pipeline.shaderDefines.values().containsKey(ALPHA_CUTOUT))
        val grayscale = matFlags and MAT_GRAYSCALE != 0
        val base = if (index == NO_TEXTURE) null else
            FeatureMaterial(index, cutout = cutout, grayscale = grayscale, translucent = translucent,
                materialTextures = textures.hasMaterialTextures(index))
        val alpha = base?.copy(flags = TerrainLayout.VERTEX_ALPHA_FLAG)
        return ResolvedCaptureMaterial(view, base, alpha, topology, matFlags, guardianBeam)
    }

    private fun FeatureMaterial?.withDirectRadiance(direct: Boolean): FeatureMaterial? =
        if (direct) this?.copy(directRadiance = true) else this

    private fun selectRenderType(
        type: RenderType, forceEmissive: Boolean = false, extraEmission: Float = 0f,
    ): VertexConsumer {
        if (!forceEmissive && extraEmission == 0f && type === lastRenderType) return lastConsumer
        return selectResolved(type, captureMaterial(type), forceEmissive, extraEmission)
    }

    private fun selectResolved(
        type: RenderType,
        resolved: ResolvedCaptureMaterial,
        forceEmissive: Boolean = false,
        extraEmission: Float = 0f,
    ): VertexConsumer {
        val matFlags = resolved.flags
        val direct = usesDirectRadiance(resolved, forceEmissive, extraEmission)
        val consumer = sink.select(
            material = resolved.material.withDirectRadiance(direct),
            alphaMaterial = resolved.alphaMaterial.withDirectRadiance(direct),
            surfaceOffset = matFlags and MAT_SURFACE_OFFSET != 0,
            emissionLevel = resolvedEmission(resolved, forceEmissive, extraEmission),
            topology = resolved.topology,
            wrapV = matFlags and MAT_WRAP_V != 0 || resolved.guardianBeam,
            emissiveOnFullBright = !floatingGlyphs && matFlags and MAT_TEXT_PIPELINE != 0,
            defaultTint = if (matFlags and MAT_PORTAL != 0) portalTint else -1,
        )
        lastRenderType = type.takeIf {
            !forceEmissive && extraEmission == 0f && resolved.topology == PrimitiveTopology.QUADS &&
                resolved.view?.isClosed != true
        }
        lastConsumer = consumer
        return consumer
    }

    private fun tintedMaterial(
        resolved: ResolvedCaptureMaterial, color: Int, directRadiance: Boolean,
    ): FeatureMaterial? {
        val chosen = if (ARGB.alpha(color) == 255) resolved.material else resolved.alphaMaterial ?: resolved.material
        return chosen.withDirectRadiance(directRadiance)
    }

    private fun clearLastConsumer() {
        lastRenderType = null
    }

    private fun captureTopology(topology: PrimitiveTopology): Boolean = when (topology) {
        PrimitiveTopology.QUADS, PrimitiveTopology.TRIANGLES, PrimitiveTopology.TRIANGLE_STRIP -> true
        else -> false
    }

    private fun emitItemDirect(
        pose: PoseStack.Pose, light: Int, overlay: Int, tintLayers: IntArray,
        itemQuads: ItemQuads, foilType: ItemStackRenderState.FoilType,
    ) {
        val groups = GpuPoseStream.itemGroups(itemQuads)
        if (groups != null) {
            if (groups.isEmpty()) return
            val matrix = pose.pose()
            if (canGpuPoseMatrix(matrix)) {
                resolvedItemGroups.clear()
                var allPoseable = true
                for (i in 0 until groups.size) {
                    val resolved = captureMaterial(groups[i].renderType(foilType))
                    if (resolved.material != null && !canGpuPoseResolved(resolved)) {
                        allPoseable = false
                        break
                    }
                    resolvedItemGroups.add(resolved)
                }
                if (allPoseable) {
                    for (i in 0 until groups.size) {
                        val group = groups[i]
                        val resolved = resolvedItemGroups[i]
                        val groupEmission = group.lightEmission / MAX_LIGHT_LEVEL
                        val direct = usesDirectRadiance(resolved, extraEmission = groupEmission)
                        val color = tintLayers.getOrElse(group.tintIndex) { -1 }
                        val material = tintedMaterial(resolved, color, direct) ?: continue
                        sink.placeShape(
                            group.shape, matrix, material, color,
                            resolvedEmission(resolved, extraEmission = groupEmission),
                            validateTransform = false,
                        )
                    }
                    resolvedItemGroups.clear()
                    return
                }
                resolvedItemGroups.clear()
            }
        }
        quadInstance.setLightCoords(light)
        quadInstance.setOverlayCoords(overlay)
        val quads = itemQuads.all()
        for (i in 0 until quads.size) {
            val quad = quads[i]
            val info = quad.materialInfo()
            val renderType = when (foilType) {
                ItemStackRenderState.FoilType.NONE -> info.itemRenderType()
                ItemStackRenderState.FoilType.STANDARD -> info.itemGlintRenderType()
                ItemStackRenderState.FoilType.SPECIAL -> info.itemGlintSpecialRenderType()
            }
            val color = if (info.isTinted) tintLayers.getOrElse(info.tintIndex()) { -1 } else -1
            quadInstance.setColor(color)
            selectRenderType(renderType).putBakedQuad(pose, quad, quadInstance)
        }
    }

    private fun emitBlockModelDirect(
        pose: PoseStack.Pose, renderType: RenderType, parts: List<BlockStateModelPart>,
        tintLayers: IntArray, light: Int, overlay: Int,
    ) {
        val resolved = captureMaterial(renderType)
        if (resolved.material == null) return
        val matrix = pose.pose()
        val canPose = canGpuPoseMatrix(matrix) && canGpuPoseResolved(resolved)
        var consumer: VertexConsumer? = null
        for (partIndex in 0 until parts.size) {
            val part = parts[partIndex]
            val groups = if (canPose) GpuPoseStream.blockPartGroups(part) else null
            if (groups != null) {
                for (i in 0 until groups.size) {
                    val group = groups[i]
                    val groupEmission = group.lightEmission / MAX_LIGHT_LEVEL
                    val direct = usesDirectRadiance(resolved, extraEmission = groupEmission)
                    val color = tintLayers.getOrElse(group.tintIndex) { -1 }
                    val material = tintedMaterial(resolved, color, direct) ?: continue
                    sink.placeShape(
                        group.shape, matrix, material, color,
                        resolvedEmission(resolved, extraEmission = groupEmission),
                        validateTransform = false,
                    )
                }
                continue
            }
            val target = consumer ?: selectResolved(renderType, resolved).also {
                quadInstance.setLightCoords(light)
                quadInstance.setOverlayCoords(overlay)
                consumer = it
            }
            for (dir in DIRECTIONS) emitBakedQuads(pose, part.getQuads(dir), tintLayers, target)
            emitBakedQuads(pose, part.getQuads(null), tintLayers, target)
        }
    }

    private fun emitFlameDirect(pose: PoseStack, state: EntityRenderState, rotation: Quaternionf) {
        val consumer = selectRenderType(RenderTypes.entityCutoutCull(TextureAtlas.LOCATION_BLOCKS), forceEmissive = true)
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
            var u0 = sprite.u0
            val v0 = sprite.v0
            var u1 = sprite.u1
            val v1 = sprite.v1
            if (layer / 2 % 2 == 0) {
                val swap = u1
                u1 = u0
                u0 = swap
            }
            consumer.addVertex(matrix, -halfWidth, -yOffset, zOffset).setColor(-1).setUv(u1, v1)
            consumer.addVertex(matrix, halfWidth, -yOffset, zOffset).setColor(-1).setUv(u0, v1)
            consumer.addVertex(matrix, halfWidth, FLAME_SCALE - yOffset, zOffset).setColor(-1).setUv(u0, v0)
            consumer.addVertex(matrix, -halfWidth, FLAME_SCALE - yOffset, zOffset).setColor(-1).setUv(u1, v0)
            remainingHeight -= FLAME_STEP_Y
            yOffset -= FLAME_STEP_Y
            halfWidth *= FLAME_WIDTH_DECAY
            zOffset -= FLAME_STEP_Z
            layer++
        }
    }

    private fun emitLeashDirect(pose: PoseStack, leash: EntityRenderState.LeashState) {
        val consumer = selectRenderType(RenderTypes.leash())
        sink.beginSubmit()
        val dx = (leash.end.x - leash.start.x).toFloat()
        val dy = (leash.end.y - leash.start.y).toFloat()
        val dz = (leash.end.z - leash.start.z).toFloat()
        val scale = Mth.invSqrt(dx * dx + dz * dz) * LEASH_WIDTH / 2f
        val ox = dz * scale
        val oz = dx * scale
        leashMatrix.set(pose.last().pose())
            .translate(leash.offset.x.toFloat(), leash.offset.y.toFloat(), leash.offset.z.toFloat())
        for (step in 0..LEASH_STEPS) {
            emitLeashVertexPair(consumer, leashMatrix, dx, dy, dz, LEASH_WIDTH, ox, oz, step, false, leash)
        }
        for (step in LEASH_STEPS downTo 0) {
            emitLeashVertexPair(consumer, leashMatrix, dx, dy, dz, 0f, ox, oz, step, true, leash)
        }
        sink.beginSubmit()
    }

    private fun emitLeashVertexPair(
        consumer: VertexConsumer, matrix: Matrix4f, dx: Float, dy: Float, dz: Float,
        yShift: Float, ox: Float, oz: Float, step: Int, reverse: Boolean, leash: EntityRenderState.LeashState,
    ) {
        val t = step / LEASH_STEPS.toFloat()
        val shade = if (step % 2 == (if (reverse) 1 else 0)) LEASH_DARK_SHADE else 1f
        val r = LEASH_BASE_R * shade
        val g = LEASH_BASE_G * shade
        val b = LEASH_BASE_B * shade
        val x = dx * t
        val y = if (leash.slack) {
            if (dy > 0f) dy * t * t else dy - dy * (1f - t) * (1f - t)
        } else dy * t
        val z = dz * t
        consumer.addVertex(matrix, x - ox, y + yShift, z + oz).setColor(r, g, b, 1f)
        consumer.addVertex(matrix, x + ox, y + LEASH_WIDTH - yShift, z - oz).setColor(r, g, b, 1f)
    }

    private fun emitMovingBlockDirect(pose: PoseStack, state: MovingBlockRenderState, outline: Int) {
        if (outline != 0) return
        val options = mc.gameRenderer.gameRenderState().optionsRenderState
        val colors = mc.blockColors
        val renderer = movingBlockRenderer?.takeIf { movingBlockColors === colors }
            ?: ModelBlockRenderer(false, false, colors).also {
                movingBlockRenderer = it
                movingBlockColors = colors
            }
        val blockState = state.blockState
        val model = mc.modelManager.blockStateModelSet.get(blockState)
        movingBlockForceOpaque = ModelBlockRenderer.forceOpaque(options.cutoutLeaves, blockState)
        movingBlockForceTranslucent = model.hasMaterialFlag(BakedQuad.FLAG_TRANSLUCENT)
        movingBlockState = blockState
        modelPose.setIdentity()
        modelPose.mulPose(pose.last().pose())
        try {
            renderer.tesselateBlock(
                movingBlockOutput, 0f, 0f, 0f, state, state.blockPos, blockState, model,
                blockState.getSeed(state.randomSeedPos),
            )
        } finally {
            movingBlockState = null
        }
    }

    private fun canGpuPoseMatrix(matrix: Matrix4fc): Boolean =
        sink.hasPlacementStream && GpuPoseStream.isValidAffine(matrix)

    private fun canGpuPoseResolved(resolved: ResolvedCaptureMaterial): Boolean =
        resolved.topology == PrimitiveTopology.QUADS &&
            resolved.flags and (MAT_SURFACE_OFFSET or MAT_WRAP_V or MAT_GRAYSCALE or MAT_TEXT_PIPELINE) == 0 &&
            !resolved.guardianBeam

    private fun blockLightEmission(
        resolved: ResolvedCaptureMaterial, forceEmissive: Boolean = false, extraEmission: Float = 0f,
    ): Float {
        if (floatingGlyphs) return 0f
        val pipelineEmissive = forceEmissive || resolved.flags and MAT_EMISSIVE != 0 || resolved.guardianBeam
        return maxOf(if (pipelineEmissive) 1f else 0f, entityEmission, extraEmission)
    }

    private fun usesDirectRadiance(
        resolved: ResolvedCaptureMaterial, forceEmissive: Boolean = false, extraEmission: Float = 0f,
    ): Boolean = displayEmission > 0f && blockLightEmission(resolved, forceEmissive, extraEmission) <= 0f

    private fun resolvedEmission(
        resolved: ResolvedCaptureMaterial, forceEmissive: Boolean = false, extraEmission: Float = 0f,
    ): Float {
        val blockLight = blockLightEmission(resolved, forceEmissive, extraEmission)
        return if (blockLight > 0f) blockLight else displayEmission
    }

    private fun emitBakedQuads(
        pose: PoseStack.Pose, quads: List<BakedQuad>, tintLayers: IntArray, consumer: VertexConsumer,
    ) {
        for (i in 0 until quads.size) {
            val quad = quads[i]
            quadInstance.setColor(tintLayers.getOrElse(quad.materialInfo().tintIndex()) { -1 })
            consumer.putBakedQuad(pose, quad, quadInstance)
        }
    }

    private fun emitTextDirect(
        pose: PoseStack, x: Float, y: Float, text: FormattedCharSequence, dropShadow: Boolean,
        displayMode: Font.DisplayMode, light: Int, color: Int, backgroundColor: Int, outlineColor: Int,
    ) {
        val font = mc.font
        glyphPose.set(pose.last().pose())
        glyphLight = light
        if (outlineColor == 0) {
            glyphDisplayMode = displayMode
            font.prepareText(text, x, y, color, dropShadow, false, backgroundColor).visit(glyphVisitor)
        } else {
            glyphDisplayMode = Font.DisplayMode.NORMAL
            font.prepare8xTextOutline(text, x, y, outlineColor).visit(glyphVisitor)
            glyphDisplayMode = Font.DisplayMode.POLYGON_OFFSET
            font.prepareText(text, x, y, color, false, false, 0).visit(glyphVisitor)
        }
    }

    private open inner class DirectSubmitCollector : SubmitNodeCollector {
        override fun order(order: Int): OrderedSubmitNodeCollector = this

        override fun submitShadow(pose: PoseStack, radius: Float, pieces: List<EntityRenderState.ShadowPiece>) = Unit
        override fun submitShapeOutline(
            pose: PoseStack, shape: VoxelShape, renderType: RenderType, color: Int, width: Float, occluded: Boolean,
        ) = Unit
        override fun submitGizmoPrimitives(
            group: DrawableGizmoPrimitives.Group, camera: CameraRenderState, onTop: Boolean,
        ) = Unit

        override fun submitNameTag(
            pose: PoseStack, attachment: Vec3?, offset: Int, name: Component,
            seeThrough: Boolean, light: Int, camera: CameraRenderState,
        ) {
            if (capturingViewer || floatingTextMode != FloatingTextMode.RAYTRACED || attachment == null) return
            val prevFloating = floatingGlyphs
            val prevEmission = displayEmission
            val prevEntityEmission = entityEmission
            if (!prevFloating || prevEmission != 0f || prevEntityEmission != 0f) {
                floatingGlyphs = true
                displayEmission = 0f
                entityEmission = 0f
                clearLastConsumer()
            }
            pose.pushPose()
            try {
                pose.translate(attachment.x, attachment.y + NAMETAG_Y_OFFSET, attachment.z)
                pose.last().rotate(camera.orientation)
                pose.scale(NAMETAG_SCALE, -NAMETAG_SCALE, NAMETAG_SCALE)
                val x = -mc.font.width(name) / 2f
                val backgroundAlpha = mc.gameRenderer.gameRenderState().optionsRenderState
                    .getBackgroundOpacity(NAMETAG_BACKGROUND_OPACITY)
                val backgroundColor = ARGB.color(backgroundAlpha, NAMETAG_BACKGROUND_RGB)
                val textColor = if (seeThrough) -1 else ARGB.color(maxOf((backgroundAlpha + 0.75f) * 0.5f, 0.5f), -1)
                val textLight = if (seeThrough) LightCoordsUtil.lightCoordsWithEmission(light, 2) else light
                emitTextDirect(
                    pose, x, offset.toFloat(), name.visualOrderText, false, Font.DisplayMode.NORMAL,
                    textLight, textColor, backgroundColor, 0,
                )
            } finally {
                pose.popPose()
                if (!prevFloating || prevEmission != 0f || prevEntityEmission != 0f) {
                    floatingGlyphs = prevFloating
                    displayEmission = prevEmission
                    entityEmission = prevEntityEmission
                    clearLastConsumer()
                }
            }
        }

        override fun submitText(
            pose: PoseStack, x: Float, y: Float, text: FormattedCharSequence, dropShadow: Boolean,
            displayMode: Font.DisplayMode, light: Int, color: Int, backgroundColor: Int, outlineColor: Int,
        ) = emitTextDirect(pose, x, y, text, dropShadow, displayMode, light, color, backgroundColor, outlineColor)

        override fun submitTextBackground(
            pose: PoseStack, x0: Float, y0: Float, x1: Float, y1: Float,
            color: Int, displayMode: Font.DisplayMode, light: Int,
        ) {
            glyphPose.set(pose.last().pose())
            glyphLight = light
            glyphDisplayMode = displayMode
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
            sink.beginSubmit()
            modelPose.last().set(pose.last())
            capturingModelGroup = true
            try {
                model.setupAnim(state)
                val target = if (uvMapping != null) uvMapping.wrap(consumer) else consumer
                model.renderToBuffer(modelPose, target, light, overlay, tint)
            } finally {
                capturingModelGroup = false
            }
        }

        override fun submitItem(
            pose: PoseStack, displayContext: ItemDisplayContext, light: Int, overlay: Int, outline: Int,
            tintLayers: IntArray, itemQuads: ItemQuads, foilType: ItemStackRenderState.FoilType,
        ) {
            if (outline != 0) return
            emitItemDirect(pose.last(), light, overlay, tintLayers, itemQuads, foilType)
        }

        override fun submitBlockModel(
            pose: PoseStack, renderType: RenderType, parts: List<BlockStateModelPart>,
            tintLayers: IntArray, light: Int, overlay: Int, outline: Int,
        ) {
            if (outline != 0) return
            emitBlockModelDirect(pose.last(), renderType, parts, tintLayers, light, overlay)
        }

        override fun submitCustomGeometry(
            pose: PoseStack, renderType: RenderType, renderer: SubmitNodeCollector.CustomGeometryRenderer,
        ) {
            val resolved = captureMaterial(renderType)
            if (resolved.material == null) return
            val consumer = selectResolved(renderType, resolved)
            sink.beginSubmit()
            renderer.render(pose.last(), consumer)
        }

        override fun submitQuadParticleGroup(particles: QuadParticleRenderState) {
            clearLastConsumer()
            val reader = particles as ParticleLayerReader
            val textures = checkNotNull(textures)
            for (layer in particles.layers()) {
                val view = mc.textureManager.getTexture(layer.textureAtlasLocation()).textureView
                if (view.isClosed) continue
                val texIndex = textures.register(view)
                activeParticleMaterial = TriangleRecord.featureMaterialBits(texIndex,
                    TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG)
                reader.`lumina$forEachParticle`(layer, particleCollector)
            }
            clearLastConsumer()
        }

        override fun submitFlame(pose: PoseStack, state: EntityRenderState, rotation: Quaternionf) =
            emitFlameDirect(pose, state, rotation)

        override fun submitLeash(pose: PoseStack, leash: EntityRenderState.LeashState) =
            emitLeashDirect(pose, leash)

        override fun submitMovingBlock(pose: PoseStack, state: MovingBlockRenderState, outline: Int) =
            emitMovingBlockDirect(pose, state, outline)

        override fun <S : Any> submitCrumblingOverlay(
            model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType,
            light: Int, overlay: Int, tint: Int, crumbling: ModelFeatureRenderer.CrumblingOverlay,
        ) = Unit

        override fun submitBreakingBlockModel(
            pose: PoseStack, parts: List<BlockStateModelPart>, progress: Int, translucent: Boolean,
        ) = Unit
    }


    private class ResolvedCaptureMaterial(
        val view: GpuTextureView?,
        val material: FeatureMaterial?,
        val alphaMaterial: FeatureMaterial?,
        val topology: PrimitiveTopology,
        val flags: Int,
        val guardianBeam: Boolean,
    )

    companion object {
        private const val COLOR_TEXTURE = "Sampler0"
        private const val ALPHA_CUTOUT = "ALPHA_CUTOUT"
        private val DIRECTIONS = Direction.values()
        private val ARMOR_STAND_SLOTS = arrayOf(
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS,
            EquipmentSlot.FEET, EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
        )
        // Match vanilla SubmitNodeCollection.submitNameTag layout and default background opacity.
        private const val NAMETAG_Y_OFFSET = 0.5
        private const val NAMETAG_SCALE = 0.025f
        private const val NAMETAG_BACKGROUND_OPACITY = 0.25f
        private const val NAMETAG_BACKGROUND_RGB = -16777216
        // Match vanilla FlameFeatureRenderer.prepare quad stack geometry.
        private const val FLAME_SCALE = 1.4f
        private const val FLAME_HALF_WIDTH = 0.5f
        private const val FLAME_BASE_Z = 0.3f
        private const val FLAME_Z_PER_HEIGHT = 0.02f
        private const val FLAME_STEP_Y = 0.45f
        private const val FLAME_WIDTH_DECAY = 0.9f
        private const val FLAME_STEP_Z = 0.03f
        // Match vanilla LeashFeatureRenderer strip subdivision, width, and vertex tinting.
        private const val LEASH_STEPS = 24
        private const val LEASH_WIDTH = 0.05f
        private const val LEASH_DARK_SHADE = 0.7f
        private const val LEASH_BASE_R = 0.5f
        private const val LEASH_BASE_G = 0.4f
        private const val LEASH_BASE_B = 0.3f
        // Vanilla's first layer in assets/minecraft/shaders/core/rendertype_end_portal.fsh.
        private val portalTint = ARGB.colorFromFloat(1f, 0.022087f, 0.098399f, 0.110818f)
        private val guardianBeamTexture = Identifier.withDefaultNamespace("textures/entity/guardian/guardian_beam.png")
        private val skippedCapture = ResolvedCaptureMaterial(null, null, null, PrimitiveTopology.QUADS,
            MAT_SKIP, guardianBeam = false)
        private val pipelineFlags = Reference2IntOpenHashMap<RenderPipeline>().apply {
            defaultReturnValue(0)
            put(RenderPipelines.GLINT, MAT_SKIP)
            put(RenderPipelines.WATER_MASK, MAT_SKIP)
            put(RenderPipelines.OIT_WATER_MASK, MAT_SKIP)
            put(RenderPipelines.BANNER_PATTERN, MAT_CUTOUT)
            put(RenderPipelines.TEXT, MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_SEE_THROUGH, MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_POLYGON_OFFSET, MAT_SURFACE_OFFSET or MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_GRAYSCALE, MAT_GRAYSCALE or MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_GRAYSCALE_SEE_THROUGH, MAT_GRAYSCALE or MAT_TEXT_PIPELINE)
            put(RenderPipelines.TEXT_GRAYSCALE_POLYGON_OFFSET, MAT_SURFACE_OFFSET or MAT_GRAYSCALE or MAT_TEXT_PIPELINE)
            put(RenderPipelines.END_PORTAL, MAT_EMISSIVE or MAT_PORTAL)
            put(RenderPipelines.END_GATEWAY, MAT_EMISSIVE or MAT_PORTAL)
            put(RenderPipelines.BEACON_BEAM_OPAQUE, MAT_EMISSIVE or MAT_WRAP_V)
            put(RenderPipelines.BEACON_BEAM_TRANSLUCENT, MAT_EMISSIVE or MAT_WRAP_V)
            put(RenderPipelines.END_CRYSTAL_BEAM, MAT_WRAP_V)
            put(RenderPipelines.LIGHTNING, MAT_EMISSIVE)
            put(RenderPipelines.DRAGON_RAYS, MAT_EMISSIVE)
            put(RenderPipelines.CRUMBLING, MAT_CUTOUT or MAT_SURFACE_OFFSET)
            put(RenderPipelines.EYES, MAT_EMISSIVE)
            put(RenderPipelines.ENTITY_TRANSLUCENT_EMISSIVE, MAT_EMISSIVE)
        }
        private val active = ThreadLocal<FeatureCapture>()
        private val worldEntities = ArrayList<EntityRenderState>()
        private val entitySelfEmissions = IdentityHashMap<EntityRenderState, Float>()
        private var extractedViewer: Entity? = null
        private var extractedViewerState: EntityRenderState? = null

        @JvmField
        val ALL_VISIBLE: Frustum = object : Frustum(Matrix4f(), Matrix4f()) {
            override fun isVisible(bounds: AABB): Boolean = true
            override fun pointInFrustum(x: Double, y: Double, z: Double): Boolean = true
        }

        @JvmStatic
        fun entityCaptureRole(entity: Entity): EntityCaptureRole {
            val mode = LuminaConfig.floatingTextMode
            if (entity is Display.TextDisplay) {
                return classifyFloatingEntity(
                    isTextDisplay = true, isInvisibleEmptyArmorStand = false, hasVisibleName = false, mode = mode,
                )
            }
            if (entity is ArmorStand) {
                val viewer = Minecraft.getInstance().player
                val emptyInvisible = entity.isInvisible &&
                    viewer != null && entity.isInvisibleTo(viewer) &&
                    !entity.displayFireAnimation() &&
                    hasNoEquipment(entity)
                return classifyFloatingEntity(
                    isTextDisplay = false,
                    isInvisibleEmptyArmorStand = emptyInvisible,
                    hasVisibleName = entity.isCustomNameVisible,
                    mode = mode,
                )
            }
            return EntityCaptureRole.RAYTRACE
        }

        private fun hasNoEquipment(stand: ArmorStand): Boolean {
            for (slot in ARMOR_STAND_SLOTS) {
                if (!stand.getItemBySlot(slot).isEmpty) return false
            }
            return true
        }

        @JvmStatic
        fun beginEntityExtraction(viewer: Entity?) {
            worldEntities.clear()
            entitySelfEmissions.clear()
            extractedViewer = viewer
            extractedViewerState = null
        }

        @JvmStatic
        @JvmOverloads
        fun rememberEntity(
            state: EntityRenderState,
            entity: Entity,
            role: EntityCaptureRole,
            selfEmission: Float = 0f,
        ) {
            if (selfEmission > 0f) entitySelfEmissions[state] = selfEmission
            if (entity === extractedViewer) {
                if (role == EntityCaptureRole.RAYTRACE) extractedViewerState = state
            } else if (role == EntityCaptureRole.RAYTRACE) {
                worldEntities.add(state)
            }
        }

        @JvmStatic
        fun isViewerState(state: EntityRenderState): Boolean = state === extractedViewerState

        @JvmStatic
        fun captureModelCube(
            cube: ModelPart.Cube, pose: PoseStack.Pose, sink: DirectFeatureSink,
            mapping: UvMapping?, light: Int, color: Int,
        ): Boolean {
            val capture = active.get() ?: return false
            if (sink !== capture.sink) return false
            return capture.capturingModelGroup && sink.placeCube(cube, pose.pose(), light, color, mapping)
        }
    }
}

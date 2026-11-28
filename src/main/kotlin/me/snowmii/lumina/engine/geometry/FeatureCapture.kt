package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import me.snowmii.lumina.FloatingTextMode
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker
import me.snowmii.lumina.mixin.accessor.RenderSetupAccessor
import me.snowmii.lumina.mixin.accessor.RenderTypeAccessor
import me.snowmii.lumina.mixin.accessor.TextureBindingAccessor
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.SubmitNodeStorage
import net.minecraft.client.renderer.blockentity.BeaconRenderer
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer
import net.minecraft.client.renderer.feature.CustomFeatureRenderer
import net.minecraft.client.renderer.feature.FeatureFrameContext
import net.minecraft.client.renderer.feature.FeatureRenderer
import net.minecraft.client.renderer.feature.FeatureRendererType
import net.minecraft.client.renderer.feature.FlameFeatureRenderer
import net.minecraft.client.renderer.feature.ItemFeatureRenderer
import net.minecraft.client.renderer.feature.LeashFeatureRenderer
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer
import net.minecraft.client.renderer.feature.TextFeatureRenderer
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase
import net.minecraft.client.renderer.feature.submit.SubmitNode
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.core.SectionPos
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.component.ResolvableProfile
import net.minecraft.world.level.block.entity.BeaconBeamOwner
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.IdentityHashMap
import java.util.function.Consumer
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

internal fun capturesEntityGeometry(state: EntityRenderState, mode: FloatingTextMode): Boolean =
    state !is TextDisplayEntityRenderState || mode == FloatingTextMode.RAYTRACED

internal fun displayBrightnessEmission(state: EntityRenderState): Float {
    if (state !is DisplayEntityRenderState) return 0f
    val override = state.renderState?.brightnessOverride() ?: -1
    if (override == -1) return 0f
    return maxOf(LightCoordsUtil.block(override), LightCoordsUtil.sky(override)) / DIFFUSE_RADIANCE_DIVISOR
}

internal class FeatureCaptureOutput(
    private val capture: (FeatureRendererType<*>, Collection<SubmitNode>, Boolean) -> Unit,
) : FeatureRenderPhase.Output {
    private val orderedSubmits = ArrayList<SubmitNode>()
    private var orderedType: FeatureRendererType<*>? = null
    private var pendingOrdered = false

    override fun accept(submit: SubmitNode, ordered: Boolean) {
        val type = submit.featureType()
        if (type !== orderedType || ordered != pendingOrdered) flush()
        orderedType = type
        pendingOrdered = ordered
        orderedSubmits.add(submit)
    }

    override fun <S : SubmitNode> acceptFeatureGroup(
        type: FeatureRendererType<S>, submits: Collection<S>, ordered: Boolean,
    ) {
        if (submits.isEmpty()) return
        flush()
        capture(type, submits, ordered)
    }

    fun flush() {
        val type = orderedType ?: return
        try {
            capture(type, orderedSubmits, pendingOrdered)
        } finally {
            clear()
        }
    }

    fun clear() {
        orderedSubmits.clear()
        orderedType = null
    }
}

internal class FeatureCapture {
    class Frame(
        val shouldRender: (BlockEntity) -> Boolean,
        private val captureMesh: (BlockEntity, DirectFeatureMesh?) -> DirectFeatureMesh?,
        private val owner: FeatureCapture? = null,
    ) {
        fun capture(
            entity: BlockEntity, previous: DirectFeatureMesh? = null,
            stream: DirectFeatureStream? = null,
        ): DirectFeatureMesh? =
            if (stream == null) captureMesh(entity, previous) else owner?.capture(entity, previous, stream)

        val entities: List<EntityRenderState> get() = extracted
        val cameraEntity: Entity? get() = owner?.mc?.gameRenderer?.mainCamera()?.entity()
        val firstPerson: Boolean get() = owner?.mc?.gameRenderer?.mainCamera()?.isDetached == false
        val floatingTextMode: FloatingTextMode get() = owner?.floatingTextMode ?: FloatingTextMode.RASTERIZED
        fun skinResolved(profile: ResolvableProfile): Boolean =
            owner?.mc?.playerSkinRenderCache()?.lookup(profile)?.isDone == true
        fun source(state: EntityRenderState): Entity? = sources[state]
        fun state(entity: Entity): EntityRenderState? = states[entity]
        fun isKeptSettled(entity: Entity): Boolean = keptSettled.containsKey(entity)
        fun capture(
            state: EntityRenderState, section: Long, previous: DirectFeatureMesh?,
            stream: DirectFeatureStream? = null, recycleSnapshot: Boolean = false,
        ): DirectFeatureMesh? = owner?.capture(state, section, previous, stream, recycleSnapshot)

        fun beginStreamBatch() {
            owner?.beginStreamBatch()
        }

        fun submitStreamed(entity: BlockEntity, originX: Int, originY: Int, originZ: Int): Boolean =
            owner?.submitStreamedBlockEntity(entity, originX, originY, originZ) == true

        fun submitStreamed(state: EntityRenderState, section: Long, stream: DirectFeatureStream) {
            owner?.submitStreamedEntity(state, section, stream)
        }

        fun submitStreamedNameTag(state: EntityRenderState, stream: DirectFeatureStream) {
            owner?.submitStreamedNameTag(state, stream)
        }

        fun endStreamBatch(stream: DirectFeatureStream) {
            owner?.endStreamBatch(stream)
        }

        fun discardStreamBatch() {
            owner?.discardStreamBatch()
        }

        fun captureParticles(section: Long, stream: DirectFeatureStream) {
            owner?.captureParticles(section, stream)
        }

        fun retireClosedTextures(): IntArray? = owner?.textures?.retireClosedViews()
    }

    private open class FeatureSubmitStorage : SubmitNodeStorage() {
        override fun submitShadow(pose: PoseStack, radius: Float, pieces: List<EntityRenderState.ShadowPiece>) = Unit
        override fun submitNameTag(
            pose: PoseStack, attachment: Vec3?, offset: Int, name: Component,
            seeThrough: Boolean, light: Int, camera: CameraRenderState,
        ) = Unit
    }

    private val storage = object : FeatureSubmitStorage() {
        override fun submitQuadParticleGroup(particles: QuadParticleRenderState) {
            for (layer in particles.layers()) {
                sink.particleLayer(particles, layer, textureIndex(layer.textureAtlasLocation()))
            }
        }
    }
    private val batchStorage = FeatureSubmitStorage()
    // Vanilla's SubmitNodeCollection.submitNameTag splits seeThrough tags into a backgroundless NORMAL
    // submit and a SEE_THROUGH submit carrying the background. Ray-traced tags keep occlusion while
    // preserving the vanilla background quad and text color in a single NORMAL submit.
    private val nameStorage = object : SubmitNodeStorage() {
        override fun submitNameTag(
            pose: PoseStack, attachment: Vec3?, offset: Int, name: Component,
            seeThrough: Boolean, light: Int, camera: CameraRenderState,
        ) {
            if (attachment == null) return
            pose.pushPose()
            pose.translate(attachment.x, attachment.y + NAMETAG_Y_OFFSET, attachment.z)
            pose.last().rotate(camera.orientation)
            pose.scale(NAMETAG_SCALE, -NAMETAG_SCALE, NAMETAG_SCALE)
            val x = -mc.font.width(name) / 2f
            val backgroundAlpha = mc.gameRenderer.gameRenderState().optionsRenderState
                .getBackgroundOpacity(NAMETAG_BACKGROUND_OPACITY)
            val backgroundColor = ARGB.color(backgroundAlpha, NAMETAG_BACKGROUND_RGB)
            val textColor = if (seeThrough) -1 else ARGB.color(maxOf((backgroundAlpha + 0.75f) * 0.5f, 0.5f), -1)
            val textLight = if (seeThrough) LightCoordsUtil.lightCoordsWithEmission(light, 2) else light
            order(0).submitText(
                pose, x, offset.toFloat(), name.visualOrderText, false, Font.DisplayMode.NORMAL,
                textLight, textColor, backgroundColor, 0,
            )
            pose.popPose()
        }
    }
    private val pose = PoseStack()
    private val model = CaptureFeature(ModelFeatureRenderer(), ModelFeatureRenderer.Submit::class.java)
    private val text = CaptureFeature(TextFeatureRenderer(), TextFeatureRenderer.Submit::class.java)
    private val item = CaptureFeature(ItemFeatureRenderer(), ItemFeatureRenderer.Submit::class.java)
    private val blockModel = CaptureFeature(BlockModelFeatureRenderer(), BlockModelFeatureRenderer.Submit::class.java)
    private val movingBlock = CaptureFeature(MovingBlockFeatureRenderer(), MovingBlockFeatureRenderer.Submit::class.java)
    private val custom = CaptureFeature(CustomFeatureRenderer(), CustomFeatureRenderer.Submit::class.java)
    private val leash = CaptureFeature(LeashFeatureRenderer(), LeashFeatureRenderer.Submit::class.java)
    private val flame = CaptureFeature(FlameFeatureRenderer(), FlameFeatureRenderer.Submit::class.java)
    private val sink = DirectFeatureSink()
    private val patterns = FeaturePatternCapture { captureMaterial(it).material?.textureIndex }
    private val submitOutput = FeatureCaptureOutput(::captureGroup)
    private val collectPhase = Consumer<FeatureRenderPhase<*>> { phase ->
        phase.sortInto(submitOutput)
        submitOutput.flush()
    }
    private val currentFrame = Frame(::shouldRender, { entity, previous -> capture(entity, previous, null) }, this)
    private lateinit var mc: Minecraft
    private lateinit var camera: Vec3
    private var textures: TracerTextureArray? = null
    private var context: FeatureFrameContext? = null
    private val resolvedMaterials = IdentityHashMap<RenderType, ResolvedCaptureMaterial>()
    private var lastRenderType: RenderType? = null
    private var lastConsumer: VertexConsumer = sink
    private var floatingTextMode = FloatingTextMode.RASTERIZED
    private var floatingGlyphs = false
    private var displayEmission = 0f
    private var flameGroup = false
    private var batchHasSubmits = false
    private var nameBatchHasSubmits = false
    private val particleRotation = Quaternionf()
    private val particleCorner = Vector3f()

    fun frame(mc: Minecraft, camera: Vec3, textures: TracerTextureArray): Frame {
        this.mc = mc
        this.camera = camera
        this.textures = textures
        floatingTextMode = LuminaConfig.floatingTextMode
        prepareContext(mc)
        return currentFrame
    }

    fun endFrame() {
        textures = null
        resolvedMaterials.clear()
        clearLastConsumer()
        beginEntityExtraction()
    }

    fun invalidateMeshes() {
        context = null
        resolvedMaterials.clear()
        clearLastConsumer()
    }

    private fun shouldRender(entity: BlockEntity): Boolean {
        val renderer = mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(entity)
        return renderer != null && !entity.isRemoved && entity.hasLevel() && entity.type.isValid(entity.blockState) &&
            (!renderer.shouldRenderOffScreen() || renderer is BeaconRenderer<*>) &&
            renderer.shouldRender(entity, camera)
    }

    private fun capture(entity: BlockEntity, previous: DirectFeatureMesh?, stream: DirectFeatureStream?): DirectFeatureMesh? {
        val dispatcher = mc.blockEntityRenderDispatcher
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        val renderState = dispatcher.tryExtractRenderState<BlockEntity, BlockEntityRenderState>(
            entity, level.worldPartialTicks, null, entity is BeaconBeamOwner,
        ) ?: return null
        pose.setIdentity()
        val pos = entity.blockPos
        return drain(previous, stream, pos.x, pos.y, pos.z) {
            dispatcher.submit(renderState, pose, storage, level.cameraRenderState)
        }
    }

    private fun capture(
        renderState: EntityRenderState, section: Long, previous: DirectFeatureMesh?,
        stream: DirectFeatureStream?, recycleSnapshot: Boolean = false,
    ): DirectFeatureMesh? {
        if (!capturesEntityGeometry(renderState, floatingTextMode)) return null
        val game = mc.gameRenderer
        pose.setIdentity()
        val x = SectionPos.sectionToBlockCoord(SectionPos.x(section))
        val y = SectionPos.sectionToBlockCoord(SectionPos.y(section))
        val z = SectionPos.sectionToBlockCoord(SectionPos.z(section))
        return drain(
            previous, stream, x, y, z,
            floatingText = renderState is TextDisplayEntityRenderState,
            displayEmission = displayBrightnessEmission(renderState),
            recycleSnapshot = recycleSnapshot,
        ) {
            mc.levelRenderer.entityRenderDispatcher().submit(
                renderState, game.gameRenderState().levelRenderState.cameraRenderState,
                renderState.x - x, renderState.y - y, renderState.z - z, pose, storage,
            )
        }
    }

    private fun beginStreamBatch() {
        batchHasSubmits = false
        nameBatchHasSubmits = false
    }

    private fun submitStreamedBlockEntity(entity: BlockEntity, originX: Int, originY: Int, originZ: Int): Boolean {
        val dispatcher = mc.blockEntityRenderDispatcher
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        val renderState = dispatcher.tryExtractRenderState<BlockEntity, BlockEntityRenderState>(
            entity, level.worldPartialTicks, null, entity is BeaconBeamOwner,
        ) ?: return false
        pose.setIdentity()
        val pos = entity.blockPos
        pose.translate((pos.x - originX).toDouble(), (pos.y - originY).toDouble(), (pos.z - originZ).toDouble())
        dispatcher.submit(renderState, pose, batchStorage, level.cameraRenderState)
        batchHasSubmits = true
        return true
    }

    private fun submitStreamedEntity(renderState: EntityRenderState, section: Long, stream: DirectFeatureStream) {
        if (renderState is TextDisplayEntityRenderState || displayBrightnessEmission(renderState) > 0f) {
            capture(renderState, section, null, stream)
            return
        }
        pose.setIdentity()
        mc.levelRenderer.entityRenderDispatcher().submit(
            renderState, mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState,
            renderState.x - stream.originX, renderState.y - stream.originY, renderState.z - stream.originZ,
            pose, batchStorage,
        )
        batchHasSubmits = true
    }

    private fun submitStreamedNameTag(state: EntityRenderState, stream: DirectFeatureStream) {
        if (state.nameTagAttachment == null || (state.nameTag == null && state.scoreText == null)) return
        val game = mc.gameRenderer
        val liveCamera = game.mainCamera()
        if (!liveCamera.isDetached && sources[state] === liveCamera.entity()) return
        val renderer = mc.levelRenderer.entityRenderDispatcher().getRenderer(state)
        val offset = renderer.getRenderOffset(state)
        pose.setIdentity()
        pose.translate(state.x - stream.originX + offset.x, state.y - stream.originY + offset.y,
            state.z - stream.originZ + offset.z)
        (renderer as EntityRendererInvoker).`lumina$submitNameDisplay`(
            state, pose, nameStorage, game.gameRenderState().levelRenderState.cameraRenderState,
        )
        nameBatchHasSubmits = true
    }

    private fun endStreamBatch(stream: DirectFeatureStream) {
        if (batchHasSubmits) {
            batchHasSubmits = false
            drain(null, stream, stream.originX, stream.originY, stream.originZ, batchStorage) {}
        }
        if (nameBatchHasSubmits) {
            nameBatchHasSubmits = false
            drain(null, stream, stream.originX, stream.originY, stream.originZ, nameStorage, floatingText = true) {}
        }
    }

    private fun discardStreamBatch() {
        if (batchHasSubmits) {
            batchHasSubmits = false
            batchStorage.drainPhases(discardPhase)
        }
        if (nameBatchHasSubmits) {
            nameBatchHasSubmits = false
            nameStorage.drainPhases(discardPhase)
        }
    }

    private fun captureParticles(section: Long, stream: DirectFeatureStream) {
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        if (level.particlesRenderState.particles.isEmpty()) return
        val x = SectionPos.sectionToBlockCoord(SectionPos.x(section))
        val y = SectionPos.sectionToBlockCoord(SectionPos.y(section))
        val z = SectionPos.sectionToBlockCoord(SectionPos.z(section))
        drain(null, stream, x, y, z) {
            sink.translate((camera.x - x).toFloat(), (camera.y - y).toFloat(), (camera.z - z).toFloat())
            level.particlesRenderState.submit(storage, level.cameraRenderState)
        }
    }

    private fun prepareContext(mc: Minecraft) {
        val game = mc.gameRenderer
        val options = game.gameRenderState().optionsRenderState
        val models = mc.modelManager.blockStateModelSet
        val vertices = game.renderBuffers().stagedVertexBuffer()
        val lightmap = game.lightmap()
        val current = context
        if (current == null || current.options() !== options || current.blockStateModelSet() !== models ||
            current.stagedVertexBuffer() !== vertices || current.lightmap() !== lightmap) {
            context = FeatureFrameContext(
                options, mc.font, models, mc.blockColors, mc.textureManager, mc.atlasManager, lightmap, vertices,
            )
        }
    }

    private inline fun drain(
        previous: DirectFeatureMesh?, stream: DirectFeatureStream?, x: Int, y: Int, z: Int,
        collector: SubmitNodeStorage = storage, floatingText: Boolean = false,
        displayEmission: Float = 0f, recycleSnapshot: Boolean = false, submit: () -> Unit,
    ): DirectFeatureMesh? {
        sink.beginOwner(stream, x, y, z)
        clearLastConsumer()
        floatingGlyphs = floatingText
        this.displayEmission = displayEmission
        active.set(this)
        var drained = false
        try {
            submit()
            collector.drainPhases(collectPhase)
            drained = true
            patterns.emit(sink)
            return sink.endOwner(previous, recycleSnapshot)
        } finally {
            active.set(null)
            floatingGlyphs = false
            this.displayEmission = 0f
            clearLastConsumer()
            model.clear()
            patterns.clear()
            submitOutput.clear()
            sink.discardOwner()
            if (!drained) collector.drainPhases(discardPhase)
        }
    }

    private fun textureLocation(type: RenderType): Identifier? {
        val setup: Any = (type as RenderTypeAccessor).`lumina$getState`()
        val binding: Any = (setup as RenderSetupAccessor).`lumina$getTextures`()[COLOR_TEXTURE]
            ?: return null
        return (binding as TextureBindingAccessor).`lumina$getLocation`()
    }

    private fun textureIndex(location: Identifier): Int {
        val view = mc.textureManager.getTexture(location).textureView
        return if (view.isClosed) NO_TEXTURE else checkNotNull(textures).register(view)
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
        val view = texture?.let { mc.textureManager.getTexture(it).textureView }
        val index = when {
            view == null -> TracerTextureArray.WHITE_TEXTURE_INDEX
            view.isClosed -> NO_TEXTURE
            else -> checkNotNull(textures).register(view)
        }
        val guardianBeam = texture == guardianBeamTexture
        val blended = type.hasBlending()
        val emissive = matFlags and MAT_EMISSIVE != 0 || guardianBeam
        val translucent = blended && !emissive && matFlags and MAT_CUTOUT == 0
        val cutout = !translucent && (matFlags and MAT_CUTOUT != 0 || blended ||
            pipeline.shaderDefines.values().containsKey(ALPHA_CUTOUT))
        val grayscale = matFlags and MAT_GRAYSCALE != 0
        val base = if (index == NO_TEXTURE) null else
            FeatureMaterial(index, cutout = cutout, grayscale = grayscale, translucent = translucent)
        val alpha = base?.copy(flags = TerrainLayout.VERTEX_ALPHA_FLAG)
        return ResolvedCaptureMaterial(view, base, alpha, topology, matFlags, guardianBeam)
    }

    private fun selectRenderType(type: RenderType): VertexConsumer {
        if (type === lastRenderType) return lastConsumer
        val resolved = captureMaterial(type)
        val matFlags = resolved.flags
        val emissive = !floatingGlyphs && (flameGroup || matFlags and MAT_EMISSIVE != 0 || resolved.guardianBeam)
        val emission = when {
            emissive -> 1f
            displayEmission > 0f -> -displayEmission
            else -> 0f
        }
        val consumer = sink.select(
            material = resolved.material,
            alphaMaterial = resolved.alphaMaterial,
            surfaceOffset = matFlags and MAT_SURFACE_OFFSET != 0,
            emissionLevel = emission,
            topology = resolved.topology,
            wrapV = matFlags and MAT_WRAP_V != 0 || resolved.guardianBeam,
            emissiveOnFullBright = !floatingGlyphs && matFlags and MAT_TEXT_PIPELINE != 0,
            defaultTint = if (matFlags and MAT_PORTAL != 0) portalTint else -1,
        )
        lastRenderType = type.takeIf { resolved.topology == PrimitiveTopology.QUADS && resolved.view?.isClosed != true }
        lastConsumer = consumer
        return consumer
    }

    private fun clearLastConsumer() {
        lastRenderType = null
    }

    private fun beginCaptureSubmit() {
        clearLastConsumer()
        sink.beginSubmit()
    }

    private fun captureTopology(topology: PrimitiveTopology): Boolean = when (topology) {
        PrimitiveTopology.QUADS, PrimitiveTopology.TRIANGLES, PrimitiveTopology.TRIANGLE_STRIP -> true
        else -> false
    }

    private fun captureGroup(type: FeatureRendererType<*>, submits: Collection<SubmitNode>, ordered: Boolean) {
        val context = checkNotNull(context)
        if (type === ModelFeatureRenderer.TYPE) {
            captureModels(context, submits, ordered)
            return
        }
        beginCaptureSubmit()
        val renderer = when (type) {
            TextFeatureRenderer.TYPE -> text
            ItemFeatureRenderer.TYPE -> item
            BlockModelFeatureRenderer.TYPE -> blockModel
            MovingBlockFeatureRenderer.TYPE -> movingBlock
            CustomFeatureRenderer.TYPE -> custom
            LeashFeatureRenderer.TYPE -> leash
            FlameFeatureRenderer.TYPE -> flame
            else -> return
        }
        for (submit in submits) renderer.add(submit)
        flameGroup = type === FlameFeatureRenderer.TYPE
        try {
            renderer.prepare(context, ordered)
        } finally {
            flameGroup = false
            clearLastConsumer()
        }
    }

    private fun captureModels(context: FeatureFrameContext, submits: Collection<SubmitNode>, ordered: Boolean) {
        for (node in submits) {
            val submit = node as ModelFeatureRenderer.Submit<*>
            if (!patterns.collect(submit)) model.add(submit)
        }
        if (model.isEmpty()) return
        beginCaptureSubmit()
        model.prepare(context, ordered)
    }

    private class CaptureFeature<S : SubmitNode>(
        private val renderer: FeatureRenderer<S>, private val submitType: Class<S>,
    ) {
        private val submits = ArrayList<S>()

        fun isEmpty(): Boolean = submits.isEmpty()

        fun add(submit: SubmitNode) {
            submits.add(submitType.cast(submit))
        }

        fun clear() = submits.clear()

        fun prepare(context: FeatureFrameContext, ordered: Boolean) {
            try {
                renderer.prepareGroup(context, submits, ordered)
            } finally {
                try {
                    renderer.finishExecute(context)
                } finally {
                    submits.clear()
                }
            }
        }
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
        // Match vanilla SubmitNodeCollection.submitNameTag layout and default background opacity.
        private const val NAMETAG_Y_OFFSET = 0.5
        private const val NAMETAG_SCALE = 0.025f
        private const val NAMETAG_BACKGROUND_OPACITY = 0.25f
        private const val NAMETAG_BACKGROUND_RGB = -16777216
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
        private val sources = IdentityHashMap<EntityRenderState, Entity>()
        private val states = IdentityHashMap<Entity, EntityRenderState>()
        private val keptSettled = IdentityHashMap<Entity, Entity>()
        private val extracted = ArrayList<EntityRenderState>()
        private val discardPhase = Consumer<FeatureRenderPhase<*>> { it.sortInto { _, _ -> } }

        @JvmField
        val ALL_VISIBLE: Frustum = object : Frustum(Matrix4f(), Matrix4f()) {
            override fun isVisible(bounds: AABB): Boolean = true
            override fun pointInFrustum(x: Double, y: Double, z: Double): Boolean = true
        }

        @JvmStatic
        fun beginEntityExtraction() {
            sources.clear()
            states.clear()
            keptSettled.clear()
            extracted.clear()
        }

        @JvmStatic
        fun rememberEntity(state: EntityRenderState, entity: Entity, captureGeometry: Boolean) {
            sources[state] = entity
            states[entity] = state
            if (captureGeometry || LuminaConfig.floatingTextMode == FloatingTextMode.RAYTRACED) extracted.add(state)
        }

        @JvmStatic
        fun rememberSettledEntity(entity: Entity) {
            keptSettled[entity] = entity
        }

        @JvmStatic
        fun sourceEntity(state: EntityRenderState): Entity? = sources[state]

        @JvmStatic
        fun extractedState(entity: Entity): EntityRenderState? = states[entity]

        @JvmStatic
        fun vertexBuilder(type: RenderType): VertexConsumer? = active.get()?.selectRenderType(type)

        @JvmStatic
        fun isCapturingVertices(): Boolean = active.get() != null

        @JvmStatic
        fun particleRotation(x: Float, y: Float, z: Float, w: Float): Quaternionf =
            active.get()?.particleRotation?.set(x, y, z, w) ?: Quaternionf(x, y, z, w)

        @JvmStatic
        fun particleCorner(x: Float, y: Float, z: Float): Vector3f =
            active.get()?.particleCorner?.set(x, y, z) ?: Vector3f(x, y, z)
    }
}

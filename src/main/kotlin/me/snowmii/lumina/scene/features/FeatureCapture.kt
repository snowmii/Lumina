package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.textures.PatchedTextureSpec
import me.snowmii.lumina.vk.commands.Rgba8Patch
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.model.Model
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.renderer.OrderedSubmitNodeCollector
import net.minecraft.client.renderer.SubmitNodeCollector
import net.minecraft.client.renderer.block.MovingBlockRenderState
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.blockentity.BeaconRenderer
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.resources.model.geometry.ItemQuads
import net.minecraft.core.Direction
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
import org.joml.Matrix4f
import org.joml.Quaternionf
import java.lang.reflect.Field
import java.util.*

internal class FeatureCapture(
    private val textures: BindlessTextureRegistry,
) {
    private val mc = Minecraft.getInstance()
    private val renderTypeCache = IdentityHashMap<RenderType, Int>()
    private val collector = DirectSubmitCollector()
    private val poseStack = PoseStack()
    private val cameraState = CameraRenderState()
    private val quadInstance = QuadInstance()
    private var activeStream: FeatureStream? = null
    private var activeEmission = 0f

    private var rtStateField: Field? = null
    private var setupTexturesField: Field? = null
    private var bindingLocField: Field? = null
    private var reflectionReady = false

    fun clearCache() = renderTypeCache.clear()

    fun captureBlockEntity(
        be: BlockEntity, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream,
    ) {
        if (be.isRemoved || !be.hasLevel() || !be.type.isValid(be.blockState)) return
        val renderer = mc.blockEntityRenderDispatcher.getRenderer<BlockEntity, BlockEntityRenderState>(be) ?: return
        if (renderer.shouldRenderOffScreen() && renderer !is BeaconRenderer<*>) return
        val state = try {
            renderer.createRenderState().also { renderer.extractRenderState(be, it, partialTick, Vec3.ZERO, null) }
        } catch (_: Throwable) {
            return
        }
        val pos = be.blockPos
        activeStream = stream
        activeEmission = if (be.blockState.lightEmission > 0) Emission.levelFaceRadiance(be.blockState.lightEmission) else 0f
        poseStack.setIdentity()
        poseStack.translate((pos.x - originX).toFloat(), (pos.y - originY).toFloat(), (pos.z - originZ).toFloat())
        try {
            renderer.submit(state, poseStack, collector, cameraState)
        } catch (_: Throwable) {
        } finally {
            activeStream = null
            activeEmission = 0f
        }
    }

    fun captureEntity(
        entity: Entity, originX: Int, originY: Int, originZ: Int, partialTick: Float, stream: FeatureStream,
    ) {
        val dispatcher = mc.entityRenderDispatcher
        val state = try {
            dispatcher.extractEntity(entity, partialTick)
        } catch (_: Throwable) {
            return
        }
        val ePos = entity.getPosition(partialTick)
        val selfEm = Emission.entitySelfEmission(dispatcher, entity, partialTick)
        activeStream = stream
        activeEmission = if (selfEm > 0f) Emission.levelFaceRadiance((selfEm * Emission.MAX_BLOCK_LIGHT_F).toInt()) else 0f
        poseStack.setIdentity()
        poseStack.translate((ePos.x - originX).toFloat(), (ePos.y - originY).toFloat(), (ePos.z - originZ).toFloat())
        try {
            val renderer = dispatcher.getRenderer<EntityRenderState>(state)
            val off = renderer.getRenderOffset(state)
            poseStack.translate(off.x, off.y, off.z)
            renderer.submit(state, poseStack, collector, cameraState)
        } catch (_: Throwable) {
        } finally {
            activeStream = null
            activeEmission = 0f
        }
    }

    fun captureParticles(
        particles: QuadParticleRenderState, originX: Int, originY: Int, originZ: Int, cameraPos: Vec3, stream: FeatureStream,
    ) {
        if (particles.isEmpty) return
        val dx = (cameraPos.x - originX).toFloat()
        val dy = (cameraPos.y - originY).toFloat()
        val dz = (cameraPos.z - originZ).toFloat()
        val matFlags = TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG
        val toAnchor = Matrix4f().translation(dx, dy, dz)
        for (layer in particles.layers()) {
            val flags =
                TriangleRecord.LAYER_CUTOUT or TriangleRecord.packFeatureMaterial(textureIndex(layer.textureAtlasLocation()), matFlags)
            val consumer = CaptureVertexConsumer(stream.builder, flags, nonOpaque = true, toAnchor, 0f, lightIsOwnGlow = true)
            particles.buildLayer(layer, consumer)
            consumer.finish()
        }
    }

    private fun resolveTextureIndex(type: RenderType): Int =
        renderTypeCache.getOrPut(type) {
            extractTextureLocation(type)?.let(::textureIndex) ?: TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        }

    private fun textureIndex(location: Identifier): Int {
        val tex = mc.textureManager.getTexture(location)
        val view = tex.textureView
        return if (view.isClosed) TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        else textures.register(view, if (tex is TextureAtlas) 0 else 2) {
            if (tex is TextureAtlas) null else loadFeatureSidecars(mc.resourceManager, location, tex)
        }
    }

    private fun loadFeatureSidecars(
        resources: ResourceManager,
        id: Identifier,
        texture: AbstractTexture,
    ): (() -> List<PatchedTextureSpec>?)? {
        if (!BlockAtlasIngest.mayHaveCompanion(resources, id)) return null
        val view = texture.textureView
        val w = view.getWidth(0)
        val h = view.getHeight(0)
        if (w <= 0 || h <= 0) return null
        return {
            val (nSrc, sSrc) = BlockAtlasIngest.loadCompanionPair(resources, id, w, h, w, h)
            try {
                if (nSrc == null && sSrc == null) null else {
                    val nBytes = ByteArray(w * h * 4)
                    val mBytes = ByteArray(w * h * 4)
                    for (y in 0..<h) for (x in 0..<w) {
                        val o = (y * w + x) * 4
                        val np = nSrc?.image?.getPixel(x, y) ?: 0xFF8080FF.toInt()
                        val mp = sSrc?.image?.getPixel(x, y) ?: 0xDAFF000A.toInt()
                        nBytes[o] = (np ushr 16).toByte(); nBytes[o + 1] = (np ushr 8).toByte(); nBytes[o + 2] =
                            np.toByte(); nBytes[o + 3] = (np ushr 24).toByte()
                        mBytes[o] = (mp ushr 16).toByte(); mBytes[o + 1] = (mp ushr 8).toByte(); mBytes[o + 2] =
                            mp.toByte(); mBytes[o + 3] = (mp ushr 24).toByte()
                    }
                    listOf(
                        PatchedTextureSpec(w, h, 0xFF8080FF.toInt(), listOf(Rgba8Patch(0, 0, w, h, nBytes))),
                        PatchedTextureSpec(w, h, 0xDAFFFF0A.toInt(), listOf(Rgba8Patch(0, 0, w, h, mBytes))),
                    )
                }
            } finally {
                nSrc?.close(); sSrc?.close()
            }
        }
    }

    private fun extractTextureLocation(type: RenderType): Identifier? = try {
        if (!reflectionReady) {
            reflectionReady = true
            rtStateField = RenderType::class.java.getDeclaredField("state").apply { isAccessible = true }
            val setup = rtStateField!!.get(type)
            setupTexturesField = setup.javaClass.getDeclaredField("textures").apply { isAccessible = true }
        }
        val setup = rtStateField?.get(type) ?: return null
        val map = setupTexturesField?.get(setup) as? Map<*, *> ?: return null
        val binding = map["Sampler0"] ?: return null
        val locField = bindingLocField ?: binding.javaClass.getDeclaredField("location").apply { isAccessible = true }
            .also { bindingLocField = it }
        locField.get(binding) as? Identifier
    } catch (_: Throwable) {
        null
    }

    private fun consumerFor(type: RenderType, extraEmission: Float = 0f): CaptureVertexConsumer? {
        val stream = activeStream ?: return null
        val texIdx = resolveTextureIndex(type)
        val hasSidecars = texIdx != TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX && textures.hasSidecarTextures(texIdx)
        val matFlags = if (hasSidecars) TerrainLayout.MATERIAL_TEXTURES_FLAG else 0
        val flags = TriangleRecord.LAYER_CUTOUT or TriangleRecord.packFeatureMaterial(texIdx, matFlags)
        return CaptureVertexConsumer(stream.builder, flags, nonOpaque = false, IDENTITY, maxOf(activeEmission, extraEmission))
    }

    private inner class DirectSubmitCollector : SubmitNodeCollector {
        override fun order(order: Int): OrderedSubmitNodeCollector = this
        override fun submitShadow(pose: PoseStack, radius: Float, pieces: List<EntityRenderState.ShadowPiece>) = Unit
        override fun submitShapeOutline(
            pose: PoseStack,
            shape: VoxelShape,
            renderType: RenderType,
            color: Int,
            width: Float,
            occluded: Boolean,
        ) = Unit

        override fun submitGizmoPrimitives(group: DrawableGizmoPrimitives.Group, camera: CameraRenderState, onTop: Boolean) =
            Unit

        override fun <S : Any> submitCrumblingOverlay(
            model: Model<in S>,
            state: S,
            pose: PoseStack,
            renderType: RenderType,
            light: Int,
            overlay: Int,
            tint: Int,
            crumbling: ModelFeatureRenderer.CrumblingOverlay,
        ) = Unit

        override fun submitBreakingBlockModel(
            pose: PoseStack,
            parts: List<BlockStateModelPart>,
            progress: Int,
            translucent: Boolean,
        ) = Unit

        override fun submitFlame(pose: PoseStack, state: EntityRenderState, rotation: Quaternionf) = Unit
        override fun submitLeash(pose: PoseStack, leash: EntityRenderState.LeashState) = Unit
        override fun submitMovingBlock(pose: PoseStack, state: MovingBlockRenderState, outline: Int) = Unit
        override fun submitNameTag(
            pose: PoseStack,
            attachment: Vec3?,
            offset: Int,
            name: Component,
            seeThrough: Boolean,
            light: Int,
            camera: CameraRenderState,
        ) = Unit

        override fun submitText(
            pose: PoseStack,
            x: Float,
            y: Float,
            text: FormattedCharSequence,
            dropShadow: Boolean,
            displayMode: Font.DisplayMode,
            light: Int,
            color: Int,
            backgroundColor: Int,
            outlineColor: Int,
        ) = Unit

        override fun submitTextBackground(
            pose: PoseStack,
            x0: Float,
            y0: Float,
            x1: Float,
            y1: Float,
            color: Int,
            displayMode: Font.DisplayMode,
            light: Int,
        ) = Unit

        override fun submitQuadParticleGroup(particles: QuadParticleRenderState) = Unit

        override fun <S : Any> submitModel(
            model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType,
            light: Int, overlay: Int, tint: Int, uvMapping: net.minecraft.client.renderer.texture.UvMapping?, outline: Int,
        ) {
            if (outline != 0) return
            val consumer = consumerFor(renderType) ?: return
            val mapped = if (uvMapping != null) uvMapping.wrap(consumer) else consumer
            model.setupAnim(state)
            model.renderToBuffer(pose, mapped, light, overlay, tint)
            consumer.finish()
        }

        override fun submitModelPart(
            part: ModelPart, pose: PoseStack, renderType: RenderType, light: Int, overlay: Int,
            uvMapping: net.minecraft.client.renderer.texture.UvMapping?, tint: Int, outline: Int,
        ) {
            if (outline != 0) return
            val consumer = consumerFor(renderType) ?: return
            val mapped = if (uvMapping != null) uvMapping.wrap(consumer) else consumer
            part.render(pose, mapped, light, overlay, tint)
            consumer.finish()
        }

        override fun submitBlockModel(
            pose: PoseStack, renderType: RenderType, parts: List<BlockStateModelPart>,
            tintLayers: IntArray, light: Int, overlay: Int, outline: Int,
        ) {
            if (outline != 0) return
            val consumer = consumerFor(renderType) ?: return
            quadInstance.setLightCoords(light); quadInstance.setOverlayCoords(overlay)
            for (part in parts) for (dir in SIDES) for (quad in part.getQuads(dir)) {
                quadInstance.setColor(tintLayers.getOrElse(quad.materialInfo().tintIndex()) { -1 })
                consumer.putBakedQuad(pose.last(), quad, quadInstance)
            }
            consumer.finish()
        }

        override fun submitItem(
            pose: PoseStack, displayContext: ItemDisplayContext, light: Int, overlay: Int, outline: Int,
            tintLayers: IntArray, itemQuads: ItemQuads, foilType: ItemStackRenderState.FoilType,
        ) {
            if (outline != 0) return
            quadInstance.setLightCoords(light); quadInstance.setOverlayCoords(overlay)
            for (quad in itemQuads.all()) {
                val info = quad.materialInfo()
                val rt = when (foilType) {
                    ItemStackRenderState.FoilType.NONE -> info.itemRenderType()
                    ItemStackRenderState.FoilType.STANDARD -> info.itemGlintRenderType()
                    ItemStackRenderState.FoilType.SPECIAL -> info.itemGlintSpecialRenderType()
                }
                val consumer = consumerFor(rt) ?: continue
                quadInstance.setColor(tintLayers.getOrElse(info.tintIndex()) { -1 })
                consumer.putBakedQuad(pose.last(), quad, quadInstance)
                consumer.finish()
            }
        }

        override fun submitCustomGeometry(
            pose: PoseStack,
            renderType: RenderType,
            renderer: SubmitNodeCollector.CustomGeometryRenderer,
        ) {
            val consumer = consumerFor(renderType) ?: return
            renderer.render(pose.last(), consumer)
            consumer.finish()
        }
    }

    internal class CaptureVertexConsumer(
        private val builder: MeshBucketBuilder,
        private val flags: Int,
        private val nonOpaque: Boolean,
        private val matrix: Matrix4f,
        private val baseEmission: Float,
        private val lightIsOwnGlow: Boolean = false,
    ) : VertexConsumer {
        private val verts = FloatArray(12)
        private val uvs = FloatArray(8)
        private var count = 0
        private var tint = 0xFFFFFFFF.toInt()
        private var em = baseEmission

        override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer {
            if (count == CORNERS) finish()
            val i = count++ * 3
            val tx = matrix.m00() * x + matrix.m10() * y + matrix.m20() * z + matrix.m30()
            val ty = matrix.m01() * x + matrix.m11() * y + matrix.m21() * z + matrix.m31()
            val tz = matrix.m02() * x + matrix.m12() * y + matrix.m22() * z + matrix.m32()
            verts[i] = tx; verts[i + 1] = ty; verts[i + 2] = tz
            return this
        }

        fun finish() {
            if (count == CORNERS) builder.addFeatureQuad(verts, uvs, flags, tint, em, nonOpaque)
            count = 0; em = baseEmission
        }

        override fun setColor(r: Int, g: Int, b: Int, a: Int): VertexConsumer {
            tint = (a shl 24) or (b shl 16) or (g shl 8) or r; return this
        }

        override fun setColor(color: Int): VertexConsumer {
            tint = ARGB.toABGR(color); return this
        }

        override fun setUv(u: Float, v: Float): VertexConsumer {
            uvs[count * 2 - 2] = u.coerceIn(0f, TriangleRecord.MAX_UV)
            uvs[count * 2 - 1] = v.coerceIn(0f, TriangleRecord.MAX_UV)
            return this
        }

        override fun setUv1(u: Int, v: Int): VertexConsumer = this
        override fun setUv2(u: Int, v: Int): VertexConsumer {
            if (lightIsOwnGlow) em = Emission.levelFaceRadiance(LightCoordsUtil.block(u))
            return this
        }

        override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer = this
        override fun setUv3(u: Float, v: Float): VertexConsumer = this
        override fun setLineWidth(width: Float): VertexConsumer = this
    }

    private companion object {
        val SIDES: Array<Direction?> = arrayOf(null, *Direction.entries.toTypedArray())
        val IDENTITY = Matrix4f()
        const val CORNERS = 4
    }
}

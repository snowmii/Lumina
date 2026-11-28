package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.font.GlyphInfo
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.accel.FeatureGeometryGroups
import me.snowmii.lumina.engine.accel.writeRecords
import net.minecraft.SharedConstants
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.font.GlyphRenderTypes
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph
import net.minecraft.client.model.Model
import net.minecraft.client.model.`object`.armorstand.ArmorStandModel
import net.minecraft.client.model.`object`.banner.BannerFlagModel
import net.minecraft.client.model.`object`.chest.ChestModel
import net.minecraft.client.particle.SingleQuadParticle
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.Sheets
import net.minecraft.client.renderer.SubmitNodeCollection
import net.minecraft.client.renderer.SubmitNodeStorage
import net.minecraft.client.renderer.blockentity.BannerRenderer
import net.minecraft.client.renderer.entity.state.ArmorStandRenderState
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.client.resources.model.sprite.SpriteGetter
import net.minecraft.core.Holder
import net.minecraft.core.Rotations
import net.minecraft.network.chat.Style
import net.minecraft.resources.Identifier
import net.minecraft.server.Bootstrap
import net.minecraft.util.ARGB
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.entity.BannerPattern
import net.minecraft.world.level.block.entity.BannerPatternLayers
import org.joml.Matrix4f
import java.lang.reflect.Proxy
import java.nio.IntBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal fun captureChestModel(textureIndex: Int, openness: Float = 0f): DirectFeatureMesh {
    val model = ChestModel(ChestModel.createSingleBodyLayer().bakeRoot())
    val sink = DirectFeatureSink()
    sink.beginOwner()
    model.setupAnim(openness)
    model.renderToBuffer(PoseStack(), sink.select(textureIndex, cutout = true), 0, 0, -1)
    return checkNotNull(sink.endOwner())
}

class BlockEntityCaptureTest {
    @Test
    fun unchangedEntityStateReusesItsCapture() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val model = ArmorStandModel(ArmorStandModel.createBodyLayer().bakeRoot())
        val state = ArmorStandRenderState()
        val rest = Rotations(0f, 0f, 0f)
        state.headPose = rest
        state.bodyPose = rest
        state.leftArmPose = rest
        state.rightArmPose = rest
        state.leftLegPose = rest
        state.rightLegPose = rest
        val sink = DirectFeatureSink()
        val pose = PoseStack()

        fun capture(previous: DirectFeatureMesh? = null): DirectFeatureMesh {
            sink.beginOwner()
            model.setupAnim(state)
            model.renderToBuffer(pose, sink.select(1, cutout = true), 0, 0, -1)
            return assertNotNull(sink.endOwner(previous))
        }

        val first = capture()
        assertSame(first, capture(first))
        state.headPose = Rotations(45f, 0f, 0f)
        assertNotEquals(first, capture(first))
    }

    @Test
    fun particlesCaptureTwoCutoutTrianglesPerCard() {
        val particles = QuadParticleRenderState()
        val layer = SingleQuadParticle.Layer.TRANSLUCENT
        repeat(3) { i ->
            particles.add(layer, i.toFloat(), 1f, 2f, 0f, 0f, 0f, 1f, 0.5f, 0f, 1f, 0f, 1f, -1, 0)
        }
        val sink = DirectFeatureSink()
        sink.beginOwner()
        sink.translate(0f, 0f, 10f)
        sink.particleLayer(particles, layer, 1)
        val first = assertNotNull(sink.endOwner())
        val (material, bucket) = first.buckets.entries.single()
        assertTrue(material.cutout)
        assertEquals(3, bucket.quadCount)
        assertEquals(0, bucket.tailCount)
        assertEquals(12f, bucket.quadVertices[2])
        sink.beginOwner()
        sink.translate(0f, 0f, 10f)
        sink.particleLayer(particles, layer, 1)
        assertSame(first, sink.endOwner(first))
    }

    @Test
    fun chestModelSharesClosedCaptureAndDistinguishesLidMotion() {
        val chestTexture = 1
        val closed = captureChestModel(chestTexture)
        val (material, bucket) = closed.buckets.entries.single()
        assertEquals(chestTexture, material.textureIndex)
        assertEquals(3 * 6 * 2, bucket.quadCount * 2 + bucket.tailCount)
        assertTrue(bucket.hasSameGeometry(captureChestModel(chestTexture).buckets.getValue(material)))
        assertFalse(bucket.hasSameGeometry(captureChestModel(chestTexture, 1f).buckets.getValue(material)))
    }

    @Test
    fun interleavedVanillaBannerSubmitsKeepEachClothAndItsOrderedDyes() {
        val capture = FeaturePatternCapture {
            if (it.pipeline() === RenderPipelines.BANNER_PATTERN) BANNER_PATTERN_TEXTURE else BANNER_CLOTH_TEXTURE
        }
        val first = BannerPatternLayers.Layer(
            Holder.direct(BannerPattern(Identifier.withDefaultNamespace("stripe"), "stripe")), DyeColor.BLUE,
        )
        val second = BannerPatternLayers.Layer(
            Holder.direct(BannerPattern(Identifier.withDefaultNamespace("border"), "border")), DyeColor.YELLOW,
        )
        val ids = listOf(
            Sheets.BANNER_BASE, Sheets.BANNER_PATTERN_BASE,
            Sheets.getBannerSprite(first.pattern()), Sheets.getBannerSprite(second.pattern()),
        )
        val image = NativeImage(1, 1, true)
        SpriteContents(ids.first().texture(), FrameSize(1, 1), image).use { contents ->
            val sprites = SpriteGetter { id ->
                object : TextureAtlasSprite(id.atlasLocation(), contents, ids.size, 1, ids.indexOf(id), 0, 0) {}
            }

            val patterns = listOf(first, second)
            val mesh = captureBanners(sprites, capture, patterns)
            assertEquals(2 * 6 * 2, mesh.triangleCount)
            assertEquals(2, mesh.buckets.size)
            val stacks = mesh.buckets.keys.map { assertNotNull(it.layers) }
            assertEquals(listOf(DyeColor.RED, DyeColor.GREEN).map { it.textureDiffuseColor }.toSet(),
                stacks.map { it.masks.first().tint }.toSet())
            for ((substrate, masks) in stacks) {
                assertEquals(BANNER_CLOTH_TEXTURE, substrate?.textureIndex)
                assertEquals(
                    listOf(DyeColor.BLUE.textureDiffuseColor, DyeColor.YELLOW.textureDiffuseColor),
                    masks.drop(1).map { it.tint },
                )
                assertEquals(listOf(0.25f, 0.5f, 0.75f), masks.map { it.u0 })
            }
            assertSame(mesh, captureBanners(sprites, capture, patterns, mesh))
            assertNotEquals(mesh, captureBanners(sprites, capture, patterns.reversed(), mesh))
            assertTrue(mesh.usesAnyTexture(intArrayOf(BANNER_PATTERN_TEXTURE)))
            assertStagedLayers(mesh, stacks)
        }
    }

    private fun captureBanners(
        sprites: SpriteGetter, capture: FeaturePatternCapture, layers: List<BannerPatternLayers.Layer>,
        previous: DirectFeatureMesh? = null,
    ): DirectFeatureMesh {
        val model = BannerFlagModel(BannerFlagModel.createFlagLayer(true).bakeRoot())
        val storage = SubmitNodeStorage()
        val collector = object : SubmitNodeStorage() {
            override fun order(order: Int): SubmitNodeCollection =
                object : SubmitNodeCollection(false, storage.seeThrough()) {
                    override fun <S : Any> submitModel(
                        model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType,
                        light: Int, overlay: Int, tint: Int, mapping: UvMapping?, outline: Int,
                    ) {
                        storage.order(order).solid.submit(ModelFeatureRenderer.Submit(
                            renderType, pose.last().copy(), model, state, light, overlay, tint, mapping, null,
                        ))
                    }
                }
        }
        val pose = PoseStack()
        for (dye in listOf(DyeColor.RED, DyeColor.GREEN)) {
            collector.submitModel(model, 0f, pose, 0, 0, -1, Sheets.BANNER_BASE, sprites, 0)
            BannerRenderer.submitPatterns(
                sprites, pose, collector, 0, 0, model, 0f, true, dye, BannerPatternLayers(layers),
            )
            pose.translate(2.0, 0.0, 0.0)
        }
        val output = FeatureCaptureOutput { _, submits, _ ->
            for (submit in submits) assertTrue(capture.collect(submit as ModelFeatureRenderer.Submit<*>))
        }
        val sink = DirectFeatureSink()
        sink.beginOwner()
        storage.drainPhases { phase ->
            phase.sortInto(output)
            output.flush()
        }
        capture.emit(sink)
        capture.clear()
        return assertNotNull(sink.endOwner(previous))
    }

    private fun assertStagedLayers(mesh: DirectFeatureMesh, stacks: List<FeatureTextureLayers>) {
        val packet = assertNotNull(FeatureGeometryGroups().apply { addMesh(mesh, 0L) }.pack(0L))
        val geometry = packet.geometries.single()
        assertTrue(geometry.opaque)
        val records = IntBuffer.allocate(Math.toIntExact(packet.recordBytes) / Int.SIZE_BYTES)
        packet.writeRecords(records)
        assertEquals(records.capacity(), records.position())
        val layerStart = geometry.layerOffset / Int.SIZE_BYTES
        val stackOffsets = (TriangleRecord.TANGENT_WORD until layerStart step TriangleRecord.UINTS)
            .map { records[it] }.distinct()
        val wordsPerLayer = 6
        val headerWords = 2
        val stackWords = headerWords + stacks.first().count * wordsPerLayer
        assertEquals(setOf(Int.MIN_VALUE, Int.MIN_VALUE or (stackWords * Int.SIZE_BYTES)), stackOffsets.toSet())
        for ((index, stack) in stacks.withIndex()) {
            val start = layerStart + index * stackWords
            assertEquals(stack.count, records[start])
            assertEquals(1, records[start + 1])
            val baseDyeTint = start + headerWords + wordsPerLayer * 2 - 1
            assertEquals(ARGB.toABGR(stack.masks.first().tint), records[baseDyeTint])
        }
    }

    @Test
    fun scratchCaptureReturnsThePreviousMeshUntilGeometryChanges() {
        val model = ChestModel(ChestModel.createSingleBodyLayer().bakeRoot())
        val sink = DirectFeatureSink()
        val pose = PoseStack()

        fun capture(openness: Float, previous: DirectFeatureMesh? = null): DirectFeatureMesh {
            sink.beginOwner()
            model.setupAnim(openness)
            model.renderToBuffer(pose, sink.select(1, cutout = true), 0, 0, -1)
            return checkNotNull(sink.endOwner(previous))
        }

        val closed = capture(0f)
        assertSame(closed, capture(0f, closed))
        val open = capture(1f, closed)
        assertNotEquals(closed, open)
        assertSame(open, capture(1f, open))
        val reclosed = capture(0f, open)
        val material = closed.buckets.keys.single()
        assertTrue(closed.buckets.getValue(material).hasSameGeometry(reclosed.buckets.getValue(material)))
        sink.beginOwner()
        assertNull(sink.endOwner(open))
    }

    @Test
    fun signGlyphUsesFontPageAndOffsetsPolygonOffsetFill() {
        val fontPage = Identifier.withDefaultNamespace("font/test")
        val renderTypes = GlyphRenderTypes.createForGrayscaleTexture(fontPage)
        val view = Proxy.newProxyInstance(GpuTextureView::class.java.classLoader, arrayOf(GpuTextureView::class.java)) { _, _, _ ->
            error("A glyph capture must not access GPU texture methods")
        } as GpuTextureView
        val glyph = BakedSheetGlyph(GlyphInfo.simple(1f), renderTypes, view, 0f, 0.5f, 0f, 0.5f, 0f, 1f, 0f, 1f)
            .createGlyph(0f, 0f, -1, 0, Style.EMPTY, 0f, 0f)
        assertSame(view, glyph.textureView())
        assertSame(renderTypes.polygonOffset(), glyph.renderType(Font.DisplayMode.POLYGON_OFFSET))
        val sink = DirectFeatureSink()
        sink.beginOwner()
        val textureIndex = 2
        glyph.render(Matrix4f(), sink.select(textureIndex, cutout = true, grayscale = true), 0, false)
        glyph.render(Matrix4f(), sink.select(textureIndex, cutout = true, glyphOffset = true, grayscale = true), 0, false)
        val (material, geometry) = checkNotNull(sink.endOwner()).buckets.entries.single()
        assertEquals(textureIndex, material.textureIndex)
        assertTrue(material.grayscale)
        assertEquals(2, geometry.quadCount)
        val floatsPerQuad = geometry.quadVertices.size / geometry.quadCount
        assertNotEquals(geometry.quadVertices[2], geometry.quadVertices[floatsPerQuad + 2])
    }

    private companion object {
        const val BANNER_CLOTH_TEXTURE = 2
        const val BANNER_PATTERN_TEXTURE = 3
    }
}

package me.snowmii.lumina.engine.accel.features

import com.mojang.blaze3d.font.GlyphInfo
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import net.minecraft.client.gui.font.GlyphRenderTypes
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph
import net.minecraft.client.model.Model
import net.minecraft.client.model.`object`.banner.BannerFlagModel
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.Sheets
import net.minecraft.client.renderer.SubmitNodeCollection
import net.minecraft.client.renderer.SubmitNodeStorage
import net.minecraft.client.renderer.blockentity.BannerRenderer
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.client.resources.model.sprite.SpriteGetter
import net.minecraft.core.Holder
import net.minecraft.network.chat.Style
import net.minecraft.resources.Identifier
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.entity.BannerPattern
import net.minecraft.world.level.block.entity.BannerPatternLayers
import org.joml.Matrix4f
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun DirectFeatureSink.ownerStream(draw: DirectFeatureSink.() -> Unit): DirectFeatureStream = DirectFeatureStream().also {
    beginOwner(it)
    draw()
    flush()
}

class BlockEntityCaptureTest {
    @Test
    fun interleavedVanillaBannerSubmitsCompositeEachClothAndItsOrderedDyes() {
        val composited = LinkedHashMap<FeaturePatternKey, Pair<Int, ByteArray>>()
        var nextComposite = 100
        val images = ArrayList<NativeImage>()
        val contentsList = ArrayList<SpriteContents>()
        val capture = FeaturePatternCapture(
            textureIndex = {
                if (it.pipeline() === RenderPipelines.BANNER_PATTERN) BANNER_PATTERN_TEXTURE else BANNER_CLOTH_TEXTURE
            },
            compositeTexture = { key, build ->
                composited.getOrPut(key) {
                    val (_, rgba) = assertNotNull(build())()
                    nextComposite++ to rgba
                }.first
            },
            imageOf = { images[contentsList.indexOf(it)] },
        )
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
        images += listOf(
            NativeImage(1, 1, true).apply { setPixel(0, 0, -1) },
            NativeImage(1, 1, true).apply { setPixel(0, 0, -1) },
            NativeImage(1, 1, true).apply { setPixel(0, 0, 0x80FFFFFF.toInt()) },
            NativeImage(1, 1, true).apply { setPixel(0, 0, 0x40FFFFFF.toInt()) },
        )
        ids.zip(images).mapTo(contentsList) { (id, img) -> SpriteContents(id.texture(), FrameSize(1, 1), img) }
        try {
            val sprites = SpriteGetter { id ->
                val idx = ids.indexOf(id)
                object : TextureAtlasSprite(id.atlasLocation(), contentsList[idx], ids.size, 1, idx, 0, 0) {}
            }
            val mesh = captureBanners(sprites, capture, listOf(first, second))
            assertEquals(2, composited.size)
            val entries = composited.entries.toList()
            assertEquals(listOf(DyeColor.RED, DyeColor.GREEN).map { it.textureDiffuseColor }.toSet(),
                entries.map { it.key.masks.first().tint }.toSet())
            for ((key, value) in entries) {
                assertNotNull(key.substrate)
                assertEquals(
                    listOf(DyeColor.BLUE.textureDiffuseColor, DyeColor.YELLOW.textureDiffuseColor),
                    key.masks.drop(1).map { it.tint },
                )
                assertEquals(listOf(0.25f, 0.5f, 0.75f), key.masks.map { it.u0 })
                assertEquals(255, value.second[3].toInt() and 0xFF)
            }
            assertNotEquals(entries[0].value.second.toList(), entries[1].value.second.toList())
            val packed = assertNotNull(FeatureBlases.packGeometries(mesh))
            assertTrue(packed.geometries.single().opaque)
            assertEquals(mesh.opaque.recordCount.toLong() * TriangleRecord.BYTES, packed.recordBytes)
        } finally {
            contentsList.forEach(SpriteContents::close)
        }
    }

    private fun captureBanners(
        sprites: SpriteGetter, capture: FeaturePatternCapture, layers: List<BannerPatternLayers.Layer>,
    ): DirectFeatureStream {
        val model = BannerFlagModel(BannerFlagModel.createFlagLayer(true).bakeRoot())
        val collector = object : SubmitNodeStorage() {
            override fun order(order: Int): SubmitNodeCollection =
                object : SubmitNodeCollection(false, seeThrough()) {
                    override fun <S : Any> submitModel(
                        model: Model<in S>, state: S, pose: PoseStack, renderType: RenderType,
                        light: Int, overlay: Int, tint: Int, mapping: UvMapping?, outline: Int,
                    ) {
                        assertTrue(capture.collect(model, state, pose.last(), renderType, light, overlay, tint, mapping))
                    }
                }
        }
        val pose = PoseStack()
        for (dye in listOf(DyeColor.RED, DyeColor.GREEN)) {
            collector.submitModel(model, 0f, pose, 0, 0, -1, Sheets.BANNER_BASE, sprites, 0)
            BannerRenderer.submitPatterns(sprites, pose, collector, 0, 0, model, 0f, true, dye, BannerPatternLayers(layers))
            pose.translate(2.0, 0.0, 0.0)
        }
        return DirectFeatureSink().ownerStream { capture.emit(this); capture.clear() }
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
        val textureIndex = 2
        val stream = DirectFeatureSink().ownerStream {
            glyph.render(Matrix4f(), select(FeatureMaterial(textureIndex, true, grayscale = true)), 0, false)
            glyph.render(Matrix4f(), select(FeatureMaterial(textureIndex, true, grayscale = true), surfaceOffset = true), 0, false)
        }
        assertTrue(stream.opaque.isEmpty)
        val geometry = stream.nonOpaque
        val flags = TriangleRecord.flags(geometry.quadRecords, 0)
        assertEquals(textureIndex, TriangleRecord.featureTextureIndex(flags))
        assertTrue((TriangleRecord.featureMaterialFlags(flags) and TerrainLayout.GRAYSCALE_TEXTURE_FLAG) != 0)
        assertEquals(2, geometry.quadCount)
        val floatsPerQuad = geometry.quadVertices.size / geometry.quadCount
        assertNotEquals(geometry.quadVertices[2], geometry.quadVertices[floatsPerQuad + 2])
    }

    @Test
    fun activeBlockEntitySettlesOnlyAfterSkiRentalTicksOfIdenticalGeometry() {
        val be = TrackedOwner(0L)
        assertTrue(!be.observe(hash = 10L, gameTime = 1L, blocked = false, settledInSection = 0))
        assertTrue(!be.observe(hash = 10L, gameTime = 1L, blocked = false, settledInSection = 0))
        assertTrue(!be.observe(hash = 10L, gameTime = 2L, blocked = false, settledInSection = 0))
        assertTrue(be.observe(hash = 10L, gameTime = 3L, blocked = false, settledInSection = 0))

        be.reset()
        assertTrue(!be.observe(hash = 1L, gameTime = 10L, blocked = false, settledInSection = 0))
        assertTrue(!be.observe(hash = 2L, gameTime = 11L, blocked = false, settledInSection = 0))
        assertTrue(!be.observe(hash = 2L, gameTime = 12L, blocked = false, settledInSection = 0))
        assertTrue(be.observe(hash = 2L, gameTime = 13L, blocked = false, settledInSection = 0))

        be.reset()
        assertTrue(!be.observe(hash = 5L, gameTime = 100L, blocked = false, settledInSection = 10))
        for (tick in 101L..109L) {
            assertTrue(!be.observe(hash = 5L, gameTime = tick, blocked = false, settledInSection = 10))
        }
        assertTrue(be.observe(hash = 5L, gameTime = 110L, blocked = false, settledInSection = 10))
    }

    private companion object {
        const val BANNER_CLOTH_TEXTURE = 2
        const val BANNER_PATTERN_TEXTURE = 3
    }
}

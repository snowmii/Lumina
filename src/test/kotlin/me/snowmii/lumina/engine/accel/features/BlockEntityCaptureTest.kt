package me.snowmii.lumina.engine.accel.features

import com.mojang.blaze3d.font.GlyphInfo
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.features.DirectFeatureSink
import me.snowmii.lumina.engine.accel.features.DirectFeatureStream
import me.snowmii.lumina.engine.accel.features.FeatureGeometryGroups
import me.snowmii.lumina.engine.accel.features.FeatureMaterial
import me.snowmii.lumina.engine.accel.features.FeaturePatternCapture
import me.snowmii.lumina.engine.accel.features.FeaturePatternKey
import me.snowmii.lumina.engine.accel.features.GpuPoseStream
import net.minecraft.client.gui.font.GlyphRenderTypes
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph
import net.minecraft.client.model.Model
import net.minecraft.client.model.`object`.banner.BannerFlagModel
import net.minecraft.client.model.`object`.chest.ChestModel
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
import net.minecraft.core.BlockPos
import net.minecraft.core.Holder
import net.minecraft.network.chat.Style
import net.minecraft.resources.Identifier
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.entity.BannerPattern
import net.minecraft.world.level.block.entity.BannerPatternLayers
import org.joml.Matrix4f
import java.lang.reflect.Proxy
import java.nio.IntBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun DirectFeatureSink.ownerStream(
    x: Int = 0, y: Int = 0, z: Int = 0, placements: GpuPoseStream? = null,
    draw: DirectFeatureSink.() -> Unit,
): DirectFeatureStream = DirectFeatureStream().also {
    beginOwner(it, x, y, z, placements)
    draw()
    endOwner()
}

internal fun appendChestModel(stream: DirectFeatureStream, pos: BlockPos, textureIndex: Int, openness: Float = 0f) {
    val sink = DirectFeatureSink()
    sink.beginOwner(stream, pos.x, pos.y, pos.z)
    renderChest(sink, textureIndex, openness)
    sink.endOwner()
}

private fun renderChest(sink: DirectFeatureSink, textureIndex: Int, openness: Float) {
    val model = ChestModel(ChestModel.createSingleBodyLayer().bakeRoot())
    model.setupAnim(openness)
    model.renderToBuffer(PoseStack(), sink.select(FeatureMaterial(textureIndex, true)), 0, 0, -1)
}

class BlockEntityCaptureTest {
    @Test
    fun particlesCaptureTwoCutoutTrianglesPerCard() {
        val poses = GpuPoseStream()
        val packedMaterial = TriangleRecord.featureMaterialBits(1,
            TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG)
        DirectFeatureSink().ownerStream(placements = poses) {
            repeat(3) { i ->
                addParticle(i.toFloat(), 1f, 12f, 0.5f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, packedMaterial, -1, 0f)
            }
            addParticle(5f, 1f, 12f, 0.5f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, packedMaterial, 0x00FFFFFF, 0f)
        }
        assertEquals(3, poses.particles.count)
        assertEquals(6, poses.particles.triangleCount)
        assertEquals(12f, poses.particles.floats[2])
        val packet = assertNotNull(FeatureGeometryGroups().apply { includeParticles(poses.particles) }.pack(0L))
        assertEquals(6, packet.triangleCount)
        assertNotNull(packet.particlePlan)
    }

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
        val baseImage = NativeImage(1, 1, true).apply { setPixel(0, 0, -1) }
        val patternBaseImage = NativeImage(1, 1, true).apply { setPixel(0, 0, -1) }
        val firstImage = NativeImage(1, 1, true).apply { setPixel(0, 0, 0x80FFFFFF.toInt()) }
        val secondImage = NativeImage(1, 1, true).apply { setPixel(0, 0, 0x40FFFFFF.toInt()) }
        images += listOf(baseImage, patternBaseImage, firstImage, secondImage)
        ids.zip(images).mapTo(contentsList) { (id, img) -> SpriteContents(id.texture(), FrameSize(1, 1), img) }
        try {
            val sprites = SpriteGetter { id ->
                val idx = ids.indexOf(id)
                object : TextureAtlasSprite(id.atlasLocation(), contentsList[idx], ids.size, 1, idx, 0, 0) {}
            }

            val patterns = listOf(first, second)
            val mesh = captureBanners(sprites, capture, patterns)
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
            assertStagedLayers(mesh)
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
            BannerRenderer.submitPatterns(
                sprites, pose, collector, 0, 0, model, 0f, true, dye, BannerPatternLayers(layers),
            )
            pose.translate(2.0, 0.0, 0.0)
        }
        return DirectFeatureSink().ownerStream {
            capture.emit(this)
            capture.clear()
        }
    }

    private fun assertStagedLayers(mesh: DirectFeatureStream) {
        val packet = assertNotNull(FeatureGeometryGroups().apply { addStream(mesh) }.pack(0L))
        assertTrue(packet.geometries.single().opaque)
        val records = IntBuffer.allocate(Math.toIntExact(packet.recordBytes) / Int.SIZE_BYTES)
        packet.writeRecords(records)
        assertEquals(records.capacity(), records.position())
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
    fun gpuPoseStreamContentEqualsDetectsTransformAndParticleChanges() {
        val a = GpuPoseStream()
        val b = GpuPoseStream()
        assertTrue(a.contentEquals(b))
        val packedMaterial = TriangleRecord.featureMaterialBits(1,
            TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG)
        a.particles.add(1f, 2f, 3f, 0.5f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, packedMaterial, -1, 0f)
        assertTrue(!a.contentEquals(b))
        b.particles.add(1f, 2f, 3f, 0.5f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, packedMaterial, -1, 0f)
        assertTrue(a.contentEquals(b))
        b.particles.clear()
        b.particles.add(1.5f, 2f, 3f, 0.5f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, packedMaterial, -1, 0f)
        assertTrue(!a.contentEquals(b))
    }

    private companion object {
        const val BANNER_CLOTH_TEXTURE = 2
        const val BANNER_PATTERN_TEXTURE = 3
    }
}

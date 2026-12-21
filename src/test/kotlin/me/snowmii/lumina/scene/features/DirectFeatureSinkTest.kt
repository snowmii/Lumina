package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.math.Axis
import com.mojang.math.Transformation
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.features.DirectFeatureSink
import me.snowmii.lumina.scene.features.DirectFeatureStream
import me.snowmii.lumina.scene.features.DirectMaterialBucket
import me.snowmii.lumina.scene.features.FeatureMaterial
import me.snowmii.lumina.materials.Emission
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.entity.ItemFrameRenderer
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
import net.minecraft.client.renderer.feature.FeatureRendererType
import net.minecraft.client.renderer.feature.submit.SubmitNode
import net.minecraft.client.renderer.rendertype.RenderTypes
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.Direction
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.entity.Display
import org.joml.Matrix3x2f
import org.joml.Matrix4f
import org.joml.Vector3f
import java.util.EnumSet
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectFeatureSinkTest {
    @Test
    fun clearParticlesLeaveNoGeometryWhileMixedAlphaQuadsSurvive() {
        val sink = DirectFeatureSink()
        val stream = DirectFeatureStream()
        fun capture(firstAlpha: Int, secondAlpha: Int, topology: PrimitiveTopology) {
            stream.clear()
            sink.beginOwner(stream)
            val vertices = sink.select(FeatureMaterial(2, true, flags = TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG), topology = topology, emissiveOnFullBright = true)
            vertices.addVertex(0f, 0f, 0f).setColor(255, 255, 255, firstAlpha).setLight(LightCoordsUtil.FULL_BRIGHT)
            vertices.addVertex(1f, 0f, 0f).setColor(255, 255, 255, secondAlpha)
            vertices.addVertex(1f, 1f, 0f).setColor(255, 255, 255, 0)
            if (topology == PrimitiveTopology.QUADS) vertices.addVertex(0f, 1f, 0f).setColor(255, 255, 255, 0)
            sink.flush()
        }

        capture(0, 0, PrimitiveTopology.QUADS)
        assertEquals(0, stream.triangleCount)
        capture(0, 0, PrimitiveTopology.TRIANGLES)
        assertEquals(0, stream.triangleCount)
        capture(128, 64, PrimitiveTopology.QUADS)
        assertEquals(2, stream.triangleCount)
        capture(128, 64, PrimitiveTopology.TRIANGLES)
        assertEquals(1, stream.triangleCount)
    }

    @Test
    fun transformedVerticesKeepTheSamePositionsAndRecords() {
        val sink = DirectFeatureSink()
        val pose = Matrix4f().translation(3f, 4f, 0f)
        val glyphPose = Matrix3x2f().translation(3f, 4f)
        val corners = listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f)
        fun capture(emit: (VertexConsumer, Float, Float) -> VertexConsumer): DirectMaterialBucket {
            val owner = DirectFeatureStream().also { sink.beginOwner(it) }
            val vertices = sink.select(FeatureMaterial(2, true))
            for ((x, y) in corners) emit(vertices, x, y).setUv(x, y)
            return owner.also { sink.flush() }.nonOpaque
        }
        val expected = capture { vertices, x, y -> vertices.addVertex(x + 3f, y + 4f, 0f) }
        val model = capture { vertices, x, y -> vertices.addVertex(pose, x, y, 0f) }
        val glyph = capture { vertices, x, y -> vertices.addVertexWith2DPose(glyphPose, x, y) }
        for (bucket in listOf(model, glyph)) {
            assertContentEquals(expected.quadVertices, bucket.quadVertices)
            assertContentEquals(expected.quadRecords, bucket.quadRecords)
        }
    }

    @Test
    fun fadedOwnerKeepsItsVerticesAndRecordsTheFadedAlpha() {
        val sink = DirectFeatureSink()

        fun capture(alpha: Int): DirectMaterialBucket {
            val owner = DirectFeatureStream().also { sink.beginOwner(it) }
            val vertices = sink.select(FeatureMaterial(2, true))
            vertices.addVertex(0f, 0f, 0f).setUv(0f, 0f).setColor(255, 255, 255, alpha)
            vertices.addVertex(1f, 0f, 0f).setUv(1f, 0f).setColor(255, 255, 255, alpha)
            vertices.addVertex(1f, 1f, 0f).setUv(1f, 1f).setColor(255, 255, 255, alpha)
            vertices.addVertex(0f, 1f, 0f).setUv(0f, 1f).setColor(255, 255, 255, alpha)
            return owner.also { sink.flush() }.nonOpaque
        }

        val before = capture(255)
        val after = capture(128)
        assertEquals(1, before.quadCount)
        assertEquals(1, after.quadCount)
        assertEquals(0, after.tailCount)
        assertContentEquals(before.quadVertices, after.quadVertices)
        assertEquals(255, ARGB.alpha(TriangleRecord.tint(before.quadRecords, 0)))
        assertEquals(128, ARGB.alpha(TriangleRecord.tint(after.quadRecords, 0)))
    }

    @Test
    fun nonplanarQuadKeepsBothTriangleRecordsAndVertexOrder() {
        val sink = DirectFeatureSink()
        val owner = DirectFeatureStream().also { sink.beginOwner(it) }
        val vertices = sink.select(FeatureMaterial(2, false))
        vertices.addVertex(0f, 0f, 0f).setUv(0f, 0f)
        vertices.addVertex(1f, 0f, 0f).setUv(1f, 0f)
        vertices.addVertex(1f, 1f, 0f).setUv(1f, 1f)
        vertices.addVertex(0f, 1f, 1f).setUv(0f, 1f)

        val ended = owner.also { sink.flush() }
        assertTrue(ended.nonOpaque.isEmpty)
        val bucket = ended.opaque
        assertEquals(0, bucket.quadCount)
        assertEquals(2, bucket.tailCount)
        assertEquals(TriangleRecord.packedUv(bucket.tailRecords, 0, 2),
            TriangleRecord.packedUv(bucket.tailRecords, TriangleRecord.UINTS, 0))
        assertEquals(TriangleRecord.packedUv(bucket.tailRecords, 0, 0),
            TriangleRecord.packedUv(bucket.tailRecords, TriangleRecord.UINTS, 2))
    }

    @Test
    fun stripAlternatesWindingAndRestartsAtSubmitBoundary() {
        val sink = DirectFeatureSink()
        val owner = DirectFeatureStream().also { sink.beginOwner(it) }
        val vertices = sink.select(FeatureMaterial(1, false), topology = PrimitiveTopology.TRIANGLE_STRIP)
        vertices.addVertex(0f, 0f, 0f)
        vertices.addVertex(1f, 0f, 0f)
        vertices.addVertex(0f, 1f, 0f)
        vertices.addVertex(1f, 1f, 0f)
        sink.flush()
        vertices.addVertex(0f, 2f, 0f)
        vertices.addVertex(1f, 2f, 0f)
        vertices.addVertex(0f, 3f, 0f)

        val ended = owner.also { sink.flush() }
        assertTrue(ended.nonOpaque.isEmpty)
        val bucket = ended.opaque
        assertEquals(0, bucket.quadCount)
        assertEquals(3, bucket.tailCount)
        assertContentEquals(floatArrayOf(
            0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f, 0f, 0f, 1f, 1f, 0f,
            0f, 2f, 0f, 1f, 2f, 0f, 0f, 3f, 0f,
        ), bucket.tailVertices.copyOf(bucket.tailCount * DirectMaterialBucket.FLOATS_PER_TRIANGLE))
    }

    @Test
    fun wrapVWrapsOutOfRangeVerticalUvsAndPreservesInRangeUvs() {
        val sink = DirectFeatureSink()
        fun capture(wrapV: Boolean, v0: Float, v1: Float): DirectFeatureStream {
            val owner = DirectFeatureStream().also { sink.beginOwner(it) }
            val vertices = sink.select(FeatureMaterial(2, false), wrapV = wrapV, emissionLevel = 1f)
            vertices.addVertex(0f, 0f, 0f).setUv(0f, v0)
            vertices.addVertex(1f, 0f, 0f).setUv(1f, v1)
            vertices.addVertex(1f, 1f, 0f).setUv(1f, v1)
            vertices.addVertex(0f, 1f, 0f).setUv(0f, v0)
            return owner.also { sink.flush() }
        }

        val plain = capture(false, 1f, 0f).opaque
        val inRange = capture(true, 1f, 0f).opaque
        assertContentEquals(plain.quadRecords, inRange.quadRecords)

        val wrapped = capture(true, -1.75f, 6.5f).opaque
        assertEquals(1, wrapped.quadCount)
        assertEquals(0, wrapped.tailCount)
        assertEquals(0.25f, TriangleRecord.v(TriangleRecord.packedUv(wrapped.quadRecords, 0, 0)))
        assertEquals(0.5f, TriangleRecord.v(TriangleRecord.packedUv(wrapped.quadRecords, 0, 1)))
        assertEquals(1f, TriangleRecord.emission(wrapped.quadRecords, 0))
    }

    @Test
    fun particleGeometryKeepsAlphaAndFullBrightEmission() {
        val sink = DirectFeatureSink()
        fun capture(light: Int): DirectFeatureStream {
            val owner = DirectFeatureStream().also { sink.beginOwner(it) }
            val vertices = sink.select(FeatureMaterial(2, true, flags = TerrainLayout.PARTICLE_FLAG), emissiveOnFullBright = true)
            vertices.addVertex(0f, 0f, 0f).setColor(255, 255, 255, 128).setLight(light)
            vertices.addVertex(1f, 0f, 0f).setColor(255, 255, 255, 128).setLight(light)
            vertices.addVertex(1f, 1f, 0f).setColor(255, 255, 255, 128).setLight(light)
            vertices.addVertex(0f, 1f, 0f).setColor(255, 255, 255, 128).setLight(light)
            return owner.also { sink.flush() }
        }
        val captured = capture(LightCoordsUtil.FULL_BRIGHT)
        assertTrue(captured.opaque.isEmpty)
        val bucket = captured.nonOpaque
        assertEquals(TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
            TriangleRecord.featureMaterialFlags(TriangleRecord.flags(bucket.quadRecords, 0)))
        assertEquals(128, ARGB.alpha(TriangleRecord.tint(bucket.quadRecords, 0)))
        assertEquals(Emission.diffuseGlow(1f), TriangleRecord.emission(bucket.quadRecords, 0), HALF_FLOAT_STEP)
        assertEquals(0f, TriangleRecord.emission(capture(LightCoordsUtil.FULL_SKY).nonOpaque.quadRecords, 0))
    }

    @Test
    fun translucentTextAndGlowMapsUseExpectedLayerTintAndEmission() {
        val sink = DirectFeatureSink()
        val color = ARGB.color(0.5f, -1)
        val glowMapLight = LightCoordsUtil.FULL_BRIGHT - ItemFrameRenderer.BRIGHT_MAP_LIGHT_ADJUSTMENT
        fun capture(emissiveOnFullBright: Boolean, light: Int): IntArray {
            val owner = DirectFeatureStream().also { sink.beginOwner(it) }
            val material = FeatureMaterial(2, cutout = false, grayscale = true, translucent = true)
            val vertices = sink.select(material, emissionLevel = 0f, emissiveOnFullBright = emissiveOnFullBright)
            vertices.addVertex(0f, 0f, 0f).setUv(0f, 0f).setColor(color).setLight(light)
            vertices.addVertex(1f, 0f, 0f).setUv(1f, 0f).setColor(color).setLight(light)
            vertices.addVertex(1f, 1f, 0f).setUv(1f, 1f).setColor(color).setLight(light)
            vertices.addVertex(0f, 1f, 0f).setUv(0f, 1f).setColor(color).setLight(light)
            return owner.also { sink.flush() }.nonOpaque.quadRecords
        }

        val glyph = capture(emissiveOnFullBright = false, light = LightCoordsUtil.FULL_BRIGHT)
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, TriangleRecord.flags(glyph, 0) and TriangleRecord.LAYER_MASK)
        assertEquals(127, ARGB.alpha(TriangleRecord.tint(glyph, 0)))
        assertEquals(0f, TriangleRecord.emission(glyph, 0))
        assertEquals(Emission.diffuseGlow(1f), TriangleRecord.emission(capture(emissiveOnFullBright = true, light = LightCoordsUtil.FULL_BRIGHT), 0), HALF_FLOAT_STEP)
        assertEquals(Emission.diffuseGlow(1f), TriangleRecord.emission(capture(emissiveOnFullBright = true, light = glowMapLight), 0), HALF_FLOAT_STEP)
    }

    @Test
    fun positionOnlyGeometryUsesFallbackTintAndDecalOffsetsAlongTheNormal() {
        val sink = DirectFeatureSink()
        val tint = ARGB.color(255, 20, 5, 40)
        val owner = DirectFeatureStream().also { sink.beginOwner(it) }
        val vertices = sink.select(FeatureMaterial(1, false), surfaceOffset = true, defaultTint = tint, topology = PrimitiveTopology.TRIANGLES, emissionLevel = 1f)
        vertices.addVertex(0f, 0f, 0f)
        vertices.addVertex(1f, 0f, 0f)
        vertices.addVertex(0f, 1f, 0f)

        val mesh = owner.also { sink.flush() }
        assertTrue(mesh.nonOpaque.isEmpty)
        val records = mesh.opaque.tailRecords
        val recordedTint = TriangleRecord.tint(records, 0)
        assertEquals(ARGB.red(tint), recordedTint and 0xFF)
        assertTrue(mesh.opaque.tailVertices[2] > 0f)
        assertEquals(1f, TriangleRecord.emission(records, 0))
    }

    @Test
    fun bakedAndFoilQuadsMatchVertexSubmissionIncludingTintAndEmission() {
        val atlas = Identifier.withDefaultNamespace("textures/atlas/lumina_test.png")
        val spriteId = Identifier.withDefaultNamespace("lumina_test")
        SpriteContents(spriteId, FrameSize(1, 1), NativeImage(1, 1, true)).use { contents ->
            val sprite = object : TextureAtlasSprite(atlas, contents, 1, 1, 0, 0, 0) {}
            val type = RenderTypes.entitySolid(atlas)
            val material = BakedQuad.MaterialInfo(sprite, ChunkSectionLayer.SOLID, type, type, type, -1, null, 0)
            val baked = BakedQuad(
                Vector3f(0f, 0f, 0f), Vector3f(1f, 0f, 0f), Vector3f(1f, 1f, 0f), Vector3f(0f, 1f, 0f),
                UVPair.pack(0.125f, 0.25f), UVPair.pack(0.625f, 0.25f),
                UVPair.pack(0.625f, 0.75f), UVPair.pack(0.125f, 0.75f), Direction.SOUTH, material,
            )
            val pose = PoseStack().apply {
                translate(2f, -3f, 4f)
                rotateDegrees(Axis.YP, 17f)
                scale(0.5f, 1.5f, 0.75f)
            }.last()
            val glintPose = PoseStack().apply { scale(2f, 2f, 2f) }.last()
            val instance = QuadInstance().apply {
                setColor(0x91ABCDEF.toInt())
                setColor(3, 0xE0102040.toInt())
                setLightCoords(LightCoordsUtil.FULL_BRIGHT)
                setLightCoords(3, LightCoordsUtil.FULL_SKY)
            }

            fun capture(draw: (VertexConsumer) -> Unit): DirectFeatureStream {
                val sink = DirectFeatureSink()
                val owner = DirectFeatureStream().also { sink.beginOwner(it) }
                draw(sink.select(FeatureMaterial(2, true), emissiveOnFullBright = true))
                return owner.also { sink.flush() }
            }

            fun submitVertices(vertices: VertexConsumer, bulk: Boolean) {
                val position = Vector3f()
                val normal = pose.transformNormal(baked.direction().unitVec3f, Vector3f())
                for (corner in 0..<BakedQuad.VERTEX_COUNT) {
                    pose.pose().transformPosition(baked.position(corner), position)
                    val uv = baked.packedUV(corner)
                    val color = instance.getColor(corner)
                    val light = instance.getLightCoordsWithEmission(corner, baked.materialInfo().lightEmission())
                    val u = UVPair.unpackU(uv)
                    val v = UVPair.unpackV(uv)
                    if (bulk) {
                        vertices.addVertex(position.x, position.y, position.z, color, u, v, instance.overlayCoords(),
                            light, normal.x, normal.y, normal.z)
                    } else {
                        vertices.addVertex(position.x, position.y, position.z).setColor(color).setUv(u, v)
                            .setOverlay(instance.overlayCoords()).setLight(light).setNormal(normal.x, normal.y, normal.z)
                    }
                }
            }

            val reference = capture { submitVertices(it, bulk = false) }
            for (captured in listOf(
                capture { it.putBakedQuad(pose, baked, instance) },
                capture { it.putBakedQuadWithGlint(pose, baked, instance, glintPose) },
                capture { submitVertices(it, bulk = true) },
            )) {
                assertEquals(reference.opaque.isEmpty, captured.opaque.isEmpty)
                val expected = reference.nonOpaque
                val actual = captured.nonOpaque
                assertEquals(0, actual.quadCount)
                assertEquals(2, actual.tailCount)
                assertContentEquals(expected.tailVertices, actual.tailVertices)
                assertContentEquals(expected.tailRecords, actual.tailRecords)
                assertEquals(Emission.diffuseGlow(1f), TriangleRecord.emission(actual.tailRecords, 0), HALF_FLOAT_STEP)
            }
        }
    }

    @Test
    fun displayBrightnessOverrideMapsOnlyWhenPresent() {
        fun stateWithOverride(override: Int): TextDisplayEntityRenderState = TextDisplayEntityRenderState().apply {
            renderState = Display.RenderState(
                Display.GenericInterpolator.constant(Transformation.IDENTITY),
                Display.BillboardConstraints.FIXED,
                override,
                Display.FloatInterpolator.constant(0f),
                Display.FloatInterpolator.constant(0f),
                -1,
            )
        }

        assertEquals(0f, Emission.displayBrightness(EntityRenderState()))
        assertEquals(0f, Emission.displayBrightness(TextDisplayEntityRenderState()))
        assertEquals(0f, Emission.displayBrightness(stateWithOverride(-1)))
        assertEquals(0f, Emission.displayBrightness(stateWithOverride(LightCoordsUtil.pack(0, 0))))
        val full = Emission.displayBrightness(stateWithOverride(LightCoordsUtil.pack(15, 0)))
        val partial = Emission.displayBrightness(stateWithOverride(LightCoordsUtil.pack(6, 12)))
        assertEquals(full, Emission.displayBrightness(stateWithOverride(LightCoordsUtil.pack(0, 15))))
        assertTrue(full > partial && partial > 0f)
    }

    @Test
    fun featureShapeRejectsNonRectangularUvQuads() {
        val atlas = Identifier.withDefaultNamespace("textures/atlas/lumina_test.png")
        val spriteId = Identifier.withDefaultNamespace("lumina_test")
        SpriteContents(spriteId, FrameSize(1, 1), NativeImage(1, 1, true)).use { contents ->
            val sprite = object : TextureAtlasSprite(atlas, contents, 1, 1, 0, 0, 0) {}
            val type = RenderTypes.entitySolid(atlas)
            val material = BakedQuad.MaterialInfo(sprite, ChunkSectionLayer.SOLID, type, type, type, -1, null, 0)
            val rectQuad = BakedQuad(
                Vector3f(0f, 0f, 0f), Vector3f(1f, 0f, 0f), Vector3f(1f, 1f, 0f), Vector3f(0f, 1f, 0f),
                UVPair.pack(0f, 0f), UVPair.pack(1f, 0f), UVPair.pack(1f, 1f), UVPair.pack(0f, 1f),
                Direction.SOUTH, material,
            )
            val skewedQuad = BakedQuad(
                Vector3f(0f, 0f, 0f), Vector3f(1f, 0f, 0f), Vector3f(1f, 1f, 0f), Vector3f(0f, 1f, 0f),
                UVPair.pack(0f, 0f), UVPair.pack(1f, 0f), UVPair.pack(0.75f, 1f), UVPair.pack(0f, 0.5f),
                Direction.SOUTH, material,
            )
            assertTrue(FeatureShape.of(listOf(rectQuad)) != null)
            assertEquals(null, FeatureShape.of(listOf(skewedQuad)))
        }
    }

    private class TestSubmit(private val type: FeatureRendererType<TestSubmit>) : SubmitNode {
        override fun featureType(): FeatureRendererType<TestSubmit> = type
    }
}

private const val HALF_FLOAT_STEP = 1f / 1024f

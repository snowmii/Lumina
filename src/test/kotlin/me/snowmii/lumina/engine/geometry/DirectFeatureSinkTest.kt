package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.math.Axis
import com.mojang.math.Transformation
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.engine.accel.TerrainLayout
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.entity.ItemFrameRenderer
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
import net.minecraft.client.renderer.feature.FeatureRendererType
import net.minecraft.client.renderer.feature.phase.SimpleFeatureRenderPhase
import net.minecraft.client.renderer.feature.submit.SubmitNode
import net.minecraft.client.renderer.rendertype.RenderTypes
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.entity.Display
import org.joml.Matrix3x2f
import org.joml.Matrix4f
import org.joml.Vector3f
import java.util.EnumSet
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DirectFeatureSinkTest {
    @Test
    fun viewerHeadTagPartitionsThePendingQuadWithoutChangingItsTriangleRecord() {
        val sink = DirectFeatureSink()
        sink.beginOwner()
        val vertices = sink.select(2, cutout = true)
        fun quad() {
            vertices.addVertex(0f, 0f, 0f).setUv(0f, 0f)
            vertices.addVertex(1f, 0f, 0f).setUv(1f, 0f)
            vertices.addVertex(1f, 1f, 0f).setUv(1f, 1f)
            vertices.addVertex(0f, 1f, 0f).setUv(0f, 1f)
        }
        quad()
        sink.viewerHead(true)
        quad()
        sink.viewerHead(false)

        val buckets = assertNotNull(sink.endOwner()).buckets
        val body = buckets.getValue(FeatureMaterial(textureIndex = 2, cutout = true))
        val head = buckets.getValue(FeatureMaterial(textureIndex = 2, cutout = true,
            flags = TerrainLayout.VIEWER_HEAD_FLAG))
        assertEquals(1, body.quadCount)
        assertEquals(1, head.quadCount)
        assertContentEquals(body.quadRecords, head.quadRecords)
    }

    @Test
    fun eligibleCubePlacementKeepsPoseAndMaterialAlongsideLegacyFallback() {
        val sink = DirectFeatureSink()
        val placements = GpuPoseStream()
        val cube = ModelPart.Cube(0, 0, 0f, 0f, 0f, 4f, 6f, 8f,
            0f, 0f, 0f, true, 64f, 64f, EnumSet.allOf(Direction::class.java))
        val pose = PoseStack().last()
        val material = FeatureMaterial(textureIndex = 2, cutout = true)
        val tint = 0x80a0b0c0.toInt()
        sink.beginOwner(x = 16, y = 32, z = 48, placements = placements)
        sink.select(material, emissiveOnFullBright = true)
        pose.pose().translation(1f, 2f, 3f)
        assertTrue(sink.placeCube(cube, pose.pose(), LightCoordsUtil.FULL_BRIGHT, tint))

        pose.pose().translation(4f, 5f, 6f)
        val fallback = sink.select(material, surfaceOffset = true)
        assertFalse(sink.placeCube(cube, pose.pose(), LightCoordsUtil.FULL_BRIGHT, tint))
        cube.compile(pose, fallback, LightCoordsUtil.FULL_BRIGHT, 0, tint)
        assertEquals(12, assertNotNull(sink.endOwner()).triangleCount)

        val placement = placements.placements.single()
        assertEquals(12, placements.triangleCount)
        assertEquals(1f, placement.transform[3])
        assertEquals(2f, placement.transform[7])
        assertEquals(3f, placement.transform[11])
        assertEquals(TerrainLayout.VERTEX_ALPHA_FLAG, placement.material.flags)
        assertEquals(ARGB.toABGR(tint), placement.tint)
        assertEquals(1f, placement.emission)
    }

    @Test
    fun clearParticlesLeaveNoGeometryWhileMixedAlphaQuadsSurvive() {
        val sink = DirectFeatureSink()
        val stream = DirectFeatureStream()
        fun capture(firstAlpha: Int, secondAlpha: Int, topology: PrimitiveTopology) {
            stream.clear()
            sink.beginOwner(stream)
            val vertices = sink.select(2, cutout = true, topology = topology,
                flags = TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
                emissiveOnFullBright = true)
            vertices.addVertex(0f, 0f, 0f).setColor(255, 255, 255, firstAlpha).setLight(LightCoordsUtil.FULL_BRIGHT)
            vertices.addVertex(1f, 0f, 0f).setColor(255, 255, 255, secondAlpha)
            vertices.addVertex(1f, 1f, 0f).setColor(255, 255, 255, 0)
            if (topology == PrimitiveTopology.QUADS) vertices.addVertex(0f, 1f, 0f).setColor(255, 255, 255, 0)
            sink.endOwner()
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
            sink.beginOwner()
            val vertices = sink.select(2, cutout = true)
            for ((x, y) in corners) emit(vertices, x, y).setUv(x, y)
            return assertNotNull(sink.endOwner()).buckets.values.single()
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
    fun ownersReuseSnapshotsOnlyForMatchingPackedGeometry() {
        val sink = DirectFeatureSink()

        fun capture(x: Float, alpha: Int, previous: DirectFeatureMesh? = null): DirectFeatureMesh {
            sink.beginOwner()
            val vertices = sink.select(2, cutout = true)
            vertices.addVertex(x, 0f, 0f).setUv(0f, 0f).setColor(255, 255, 255, alpha)
            vertices.addVertex(x + 1f, 0f, 0f).setUv(1f, 0f).setColor(255, 255, 255, alpha)
            vertices.addVertex(x + 1f, 1f, 0f).setUv(1f, 1f).setColor(255, 255, 255, alpha)
            vertices.addVertex(x, 1f, 0f).setUv(0f, 1f).setColor(255, 255, 255, alpha)
            return assertNotNull(sink.endOwner(previous))
        }

        val first = capture(0f, 255)
        val second = capture(2f, 255, first)
        assertEquals(first.buckets.keys, second.buckets.keys)
        assertNotSame(first, second)
        assertSame(first, capture(0f, 255, first))
        assertSame(second, capture(2f, 255, second))

        val unchangedRecords = second.buckets.values.single().quadRecords.copyOf()
        val faded = capture(0f, 128, first)
        assertNotSame(first, faded)
        assertContentEquals(unchangedRecords, second.buckets.values.single().quadRecords)
        assertSame(second, capture(2f, 255, second))

        val before = first.buckets.values.single()
        val after = faded.buckets.values.single()
        assertEquals(1, before.quadCount)
        assertEquals(1, after.quadCount)
        assertEquals(0, after.tailCount)
        assertContentEquals(before.quadVertices, after.quadVertices)
        assertEquals(255, ARGB.alpha(TriangleRecord.tint(before.quadRecords, 0)))
        assertEquals(128, ARGB.alpha(TriangleRecord.tint(after.quadRecords, 0)))
        assertEquals(0, TriangleRecord.flags(before.quadRecords, 0) and TriangleRecord.FLAG_TANGENT)
    }

    @Test
    fun changingSnapshotExchangesStorageAndRemainsValidAfterTheNextOwner() {
        val sink = DirectFeatureSink()
        fun capture(x: Float, previous: DirectFeatureMesh? = null, recycle: Boolean = false): DirectFeatureMesh {
            sink.beginOwner()
            val vertices = sink.select(2, cutout = true)
            vertices.addVertex(x, 0f, 0f).setUv(0f, 0f)
            vertices.addVertex(x + 1f, 0f, 0f).setUv(1f, 0f)
            vertices.addVertex(x + 1f, 1f, 0f).setUv(1f, 1f)
            vertices.addVertex(x, 1f, 0f).setUv(0f, 1f)
            return assertNotNull(sink.endOwner(previous, recycle))
        }
        val first = capture(0f)
        val bucket = first.buckets.values.single()
        val firstStorage = bucket.quadVertices
        val second = capture(2f, first, recycle = true)
        val secondStorage = bucket.quadVertices
        assertNotSame(first, second)
        assertSame(bucket, second.buckets.values.single())
        assertSame(second, capture(2f, second, recycle = true))

        val third = capture(4f, second, recycle = true)
        assertSame(firstStorage, third.buckets.values.single().quadVertices)
        assertEquals(4f, firstStorage[0])
        capture(7f)
        assertSame(firstStorage, third.buckets.values.single().quadVertices)
        assertEquals(4f, firstStorage[0])
        assertTrue(firstStorage !== secondStorage)
    }

    @Test
    fun nonplanarQuadKeepsBothTriangleRecordsAndVertexOrder() {
        val sink = DirectFeatureSink()
        sink.beginOwner()
        val vertices = sink.select(2, cutout = false)
        vertices.addVertex(0f, 0f, 0f).setUv(0f, 0f)
        vertices.addVertex(1f, 0f, 0f).setUv(1f, 0f)
        vertices.addVertex(1f, 1f, 0f).setUv(1f, 1f)
        vertices.addVertex(0f, 1f, 1f).setUv(0f, 1f)

        val bucket = assertNotNull(sink.endOwner()).buckets.values.single()
        assertEquals(0, bucket.quadCount)
        assertEquals(2, bucket.tailCount)
        val expected = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 0f)
        assertContentEquals(expected, bucket.tailVertices.copyOf(expected.size))
        val secondFlags = TriangleRecord.flags(bucket.tailRecords, TriangleRecord.UINTS)
        assertEquals(TriangleRecord.FLAG_QUAD_SECOND_TRI, secondFlags and TriangleRecord.FLAG_QUAD_SECOND_TRI)
        assertEquals(TriangleRecord.packedUv(bucket.tailRecords, 0, 2),
            TriangleRecord.packedUv(bucket.tailRecords, TriangleRecord.UINTS, 0))
        assertEquals(TriangleRecord.packedUv(bucket.tailRecords, 0, 0),
            TriangleRecord.packedUv(bucket.tailRecords, TriangleRecord.UINTS, 2))
    }

    @Test
    fun streamComparisonUsesLiveGeometryRecordsMaterialsAndOrigin() {
        val sink = DirectFeatureSink()
        val before = DirectFeatureStream()
        val after = DirectFeatureStream()
        fun capture(
            stream: DirectFeatureStream, origin: Long = 0L, texture: Int = 2, tint: Int = 255, interiorX: Float = 1f,
        ) {
            stream.begin(origin)
            sink.beginOwner(stream, stream.originX, stream.originY, stream.originZ)
            val vertices = sink.select(texture, cutout = true)
            vertices.addVertex(0f, 0f, 0f).setUv(0f, 0f).setColor(tint, 255, 255, 255)
            vertices.addVertex(interiorX, 0f, 0f).setUv(1f, 0f)
            vertices.addVertex(1f, 1f, 0f).setUv(1f, 1f)
            vertices.addVertex(0f, 1f, 0f).setUv(0f, 1f)
            sink.endOwner()
        }

        capture(before)
        capture(after, tint = 128)
        assertFalse(before.hasSameGeometry(after))
        capture(after, interiorX = 0.5f)
        assertFalse(before.hasSameGeometry(after))
        capture(after, texture = 3)
        assertFalse(before.hasSameGeometry(after))
        capture(after, origin = SectionPos.asLong(1, 0, 0))
        assertFalse(before.hasSameGeometry(after))
        capture(after)
        assertTrue(before.hasSameGeometry(after))
        assertTrue(after.discardTextures(intArrayOf(2)))
        assertFalse(before.hasSameGeometry(after))
        before.clear()
        assertTrue(before.hasSameGeometry(after))
    }

    @Test
    fun stripAlternatesWindingAndRestartsAtSubmitBoundary() {
        val sink = DirectFeatureSink()
        sink.beginOwner()
        val vertices = sink.select(1, cutout = false, topology = PrimitiveTopology.TRIANGLE_STRIP)
        vertices.addVertex(0f, 0f, 0f)
        vertices.addVertex(1f, 0f, 0f)
        vertices.addVertex(0f, 1f, 0f)
        vertices.addVertex(1f, 1f, 0f)
        sink.beginSubmit()
        vertices.addVertex(0f, 2f, 0f)
        vertices.addVertex(1f, 2f, 0f)
        vertices.addVertex(0f, 3f, 0f)

        val bucket = assertNotNull(sink.endOwner()).buckets.values.single()
        assertEquals(0, bucket.quadCount)
        assertEquals(3, bucket.tailCount)
        assertContentEquals(floatArrayOf(
            0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f, 0f, 0f, 1f, 1f, 0f,
            0f, 2f, 0f, 1f, 2f, 0f, 0f, 3f, 0f,
        ), bucket.tailVertices)
    }

    @Test
    fun wrapVWrapsOutOfRangeVerticalUvsAndPreservesInRangeUvs() {
        val sink = DirectFeatureSink()
        fun capture(wrapV: Boolean, v0: Float, v1: Float): DirectFeatureMesh {
            sink.beginOwner()
            val vertices = sink.select(2, cutout = false, wrapV = wrapV, emissionLevel = 1f)
            vertices.addVertex(0f, 0f, 0f).setUv(0f, v0)
            vertices.addVertex(1f, 0f, 0f).setUv(1f, v1)
            vertices.addVertex(1f, 1f, 0f).setUv(1f, v1)
            vertices.addVertex(0f, 1f, 0f).setUv(0f, v0)
            return assertNotNull(sink.endOwner())
        }

        val plain = capture(false, 1f, 0f).buckets.values.single()
        val inRange = capture(true, 1f, 0f).buckets.values.single()
        assertContentEquals(plain.quadRecords, inRange.quadRecords)

        val wrapped = capture(true, -1.75f, 6.5f).buckets.values.single()
        assertEquals(1, wrapped.quadCount)
        assertEquals(0, wrapped.tailCount)
        assertEquals(0.25f, TriangleRecord.v(TriangleRecord.packedUv(wrapped.quadRecords, 0, 0)))
        assertEquals(0.5f, TriangleRecord.v(TriangleRecord.packedUv(wrapped.quadRecords, 0, 1)))
        assertEquals(1f, TriangleRecord.emission(wrapped.quadRecords, 0))
    }

    @Test
    fun particleGeometryKeepsAlphaAndFullBrightEmission() {
        val sink = DirectFeatureSink()
        fun capture(light: Int): DirectFeatureMesh {
            sink.beginOwner()
            val vertices = sink.select(2, cutout = true, flags = TerrainLayout.PARTICLE_FLAG, emissiveOnFullBright = true)
            vertices.addVertex(0f, 0f, 0f).setColor(255, 255, 255, 128).setLight(light)
            vertices.addVertex(1f, 0f, 0f).setColor(255, 255, 255, 128).setLight(light)
            vertices.addVertex(1f, 1f, 0f).setColor(255, 255, 255, 128).setLight(light)
            vertices.addVertex(0f, 1f, 0f).setColor(255, 255, 255, 128).setLight(light)
            return assertNotNull(sink.endOwner())
        }
        val (material, bucket) = capture(LightCoordsUtil.FULL_BRIGHT).buckets.entries.single()
        assertEquals(TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG, material.flags)
        assertEquals(128, ARGB.alpha(TriangleRecord.tint(bucket.quadRecords, 0)))
        assertEquals(1f, TriangleRecord.emission(bucket.quadRecords, 0))
        assertEquals(0x7FFF0000, bucket.quadRecords[4])
        assertEquals(2, bucket.quadRecords[TriangleRecord.TANGENT_WORD] and DirectFeatureSink.MATERIAL_INDEX_MASK)
        assertEquals(TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
            bucket.quadRecords[TriangleRecord.TANGENT_WORD] ushr DirectFeatureSink.MATERIAL_FLAGS_SHIFT)
        assertEquals(0f, TriangleRecord.emission(capture(LightCoordsUtil.FULL_SKY).buckets.values.single().quadRecords, 0))
    }

    @Test
    fun translucentTextAndGlowMapsUseExpectedLayerTintAndEmission() {
        val sink = DirectFeatureSink()
        val color = ARGB.color(0.5f, -1)
        val glowMapLight = LightCoordsUtil.FULL_BRIGHT - ItemFrameRenderer.BRIGHT_MAP_LIGHT_ADJUSTMENT
        fun capture(emissiveOnFullBright: Boolean, light: Int): IntArray {
            sink.beginOwner()
            val material = FeatureMaterial(2, cutout = false, grayscale = true, translucent = true)
            val vertices = sink.select(material, emissionLevel = 0f, emissiveOnFullBright = emissiveOnFullBright)
            vertices.addVertex(0f, 0f, 0f).setUv(0f, 0f).setColor(color).setLight(light)
            vertices.addVertex(1f, 0f, 0f).setUv(1f, 0f).setColor(color).setLight(light)
            vertices.addVertex(1f, 1f, 0f).setUv(1f, 1f).setColor(color).setLight(light)
            vertices.addVertex(0f, 1f, 0f).setUv(0f, 1f).setColor(color).setLight(light)
            return assertNotNull(sink.endOwner()).buckets.values.single().quadRecords
        }

        val glyph = capture(emissiveOnFullBright = false, light = LightCoordsUtil.FULL_BRIGHT)
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, TriangleRecord.flags(glyph, 0) and TriangleRecord.LAYER_MASK)
        assertEquals(127, ARGB.alpha(TriangleRecord.tint(glyph, 0)))
        assertEquals(0f, TriangleRecord.emission(glyph, 0))
        assertEquals(1f, TriangleRecord.emission(capture(emissiveOnFullBright = true, light = LightCoordsUtil.FULL_BRIGHT), 0))
        assertEquals(1f, TriangleRecord.emission(capture(emissiveOnFullBright = true, light = glowMapLight), 0))
    }

    @Test
    fun positionOnlyGeometryUsesFallbackTintAndDecalOffsetsAlongTheNormal() {
        val sink = DirectFeatureSink()
        val tint = ARGB.color(255, 20, 5, 40)
        sink.beginOwner()
        val vertices = sink.select(1, cutout = false, defaultTint = tint, decalOffset = true,
            topology = PrimitiveTopology.TRIANGLES, emissionLevel = 1f)
        vertices.addVertex(0f, 0f, 0f)
        vertices.addVertex(1f, 0f, 0f)
        vertices.addVertex(0f, 1f, 0f)

        val mesh = assertNotNull(sink.endOwner())
        val records = mesh.buckets.values.single().tailRecords
        val recordedTint = TriangleRecord.tint(records, 0)
        assertEquals(ARGB.red(tint).toFloat() / 255f, TriangleRecord.unpackUnorm8(recordedTint, 0))
        assertTrue(mesh.bounds.minZ > 0.001)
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

            fun capture(draw: (VertexConsumer) -> Unit): DirectFeatureMesh {
                val sink = DirectFeatureSink()
                sink.beginOwner()
                draw(sink.select(2, cutout = true, emissiveOnFullBright = true))
                return assertNotNull(sink.endOwner())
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
                assertEquals(reference.buckets.keys, captured.buckets.keys)
                assertEquals(reference.bounds, captured.bounds)
                val expected = reference.buckets.values.single()
                val actual = captured.buckets.values.single()
                assertEquals(0, actual.quadCount)
                assertEquals(2, actual.tailCount)
                assertContentEquals(expected.tailVertices, actual.tailVertices)
                assertContentEquals(expected.tailRecords, actual.tailRecords)
                assertEquals(1f, TriangleRecord.emission(actual.tailRecords, 0))
                assertEquals(2f / 3f, TriangleRecord.emission(actual.tailRecords, TriangleRecord.UINTS))
            }
        }
    }

    @Test
    fun submitsBatchByFeatureWithinOneOwnerAndPreserveOrderedRuns() {
        val batches = ArrayList<Batch>()
        val output = FeatureCaptureOutput { type, submits, ordered ->
            batches.add(Batch(type, submits.toList(), ordered))
        }
        val model = FeatureRendererType.create<TestSubmit>("test_model")
        val text = FeatureRendererType.create<TestSubmit>("test_text")
        val first = TestSubmit(model)
        val second = TestSubmit(model)
        val label = TestSubmit(text)
        val last = TestSubmit(model)
        val nextOwner = TestSubmit(model)

        val unordered = SimpleFeatureRenderPhase()
        unordered.submit(first)
        unordered.submit(second)
        unordered.sortInto(output)
        output.flush()

        assertEquals(1, batches.size)
        val batch = batches.single()
        assertEquals(model, batch.type)
        assertEquals(setOf(first, second), batch.submits.toSet())
        assertFalse(batch.ordered)
        batches.clear()

        output.accept(first, true)
        output.accept(second, true)
        output.accept(label, true)
        output.accept(last, true)
        output.flush()
        output.accept(nextOwner, true)
        output.flush()

        assertEquals(listOf(
            Batch(model, listOf(first, second), true),
            Batch(text, listOf(label), true),
            Batch(model, listOf(last), true),
            Batch(model, listOf(nextOwner), true),
        ), batches)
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

        assertEquals(0f, displayBrightnessEmission(EntityRenderState()))
        assertEquals(0f, displayBrightnessEmission(TextDisplayEntityRenderState()))
        assertEquals(0f, displayBrightnessEmission(stateWithOverride(-1)))
        assertEquals(0f, displayBrightnessEmission(stateWithOverride(LightCoordsUtil.pack(0, 0))))
        assertEquals(1f / PI.toFloat(), displayBrightnessEmission(stateWithOverride(LightCoordsUtil.pack(15, 0))))
        assertEquals(1f / PI.toFloat(), displayBrightnessEmission(stateWithOverride(LightCoordsUtil.pack(0, 15))))
        assertEquals(12f / (15f * PI.toFloat()), displayBrightnessEmission(stateWithOverride(LightCoordsUtil.pack(6, 12))))
    }

    private class TestSubmit(private val type: FeatureRendererType<TestSubmit>) : SubmitNode {
        override fun featureType(): FeatureRendererType<TestSubmit> = type
    }

    private data class Batch(val type: FeatureRendererType<*>, val submits: List<SubmitNode>, val ordered: Boolean)
}

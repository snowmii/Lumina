package me.snowmii.lumina.engine.accel

import com.mojang.blaze3d.vertex.VertexConsumer
import me.snowmii.lumina.engine.geometry.DirectFeatureMesh
import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.DirectMaterialBucket
import me.snowmii.lumina.engine.geometry.FeatureMaterial
import me.snowmii.lumina.engine.geometry.FeatureTextureLayer
import me.snowmii.lumina.engine.geometry.FeatureTextureLayers
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.particle.SingleQuadParticle
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import org.joml.Matrix4f
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.EnumSet
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FeatureGeometryGroupsTest {
    @Test
    fun posedTrianglesReserveTailRecordsBeforeLayerStacks() {
        val cube = ModelPart.Cube(0, 0, 0f, 0f, 0f, 4f, 6f, 8f,
            0f, 0f, 0f, false, 64f, 64f, EnumSet.of(Direction.SOUTH))
        val poses = GpuPoseStream()
        val origin = SectionPos.asLong(1, 0, 0)
        val originX = SectionPos.SECTION_SIZE
        assertTrue(poses.add(cube, Matrix4f().translation(8f, 0f, 0f), originX, 0, 0,
            FeatureMaterial(2, cutout = false), -1, 0f))
        assertTrue(poses.add(cube, Matrix4f().translation(16f, 0f, 0f), originX, 0, 0,
            FeatureMaterial(3, cutout = true), -1, 0f))
        val groups = FeatureGeometryGroups().apply { includePoses(poses) }
        val posed = assertNotNull(groups.pack(origin))
        assertEquals(origin, posed.origin)
        assertEquals(listOf(2, 2), posed.geometries.map { it.triangleCount })
        assertEquals(listOf(true, false), posed.geometries.map { it.opaque })
        assertEquals(poses.placements.last().bounds.maxX, posed.bounds.geometryBounds.maxX)
        posed.writeCpuUploads(
            vertices = { _, _, _ -> error("Pose-only packet uploaded CPU vertices") },
            records = { _, _, _ -> error("Pose-only packet uploaded CPU records") },
        )

        val layer = FeatureTextureLayer(5, 0f, 0f, 1f, 1f, -1)
        val layered = FeatureMaterial(4, cutout = true, layers = FeatureTextureLayers(null, listOf(layer)))
        val sink = DirectFeatureSink()
        sink.beginOwner()
        quad(sink.select(layered), 1f)
        groups.addMesh(assertNotNull(sink.endOwner()), origin)
        val mixed = assertNotNull(groups.pack(origin))
        assertEquals(listOf(2, 4), mixed.geometries.map { it.triangleCount })
        assertEquals(listOf(0, 1), mixed.geometries.map { it.quadCount })
        val vertexBytesPerTriangle = TerrainLayout.VERTICES_PER_TRIANGLE * TerrainLayout.VERTEX_BYTES
        val recordBytes = TriangleRecord.BYTES.toLong()
        assertEquals(listOf(
            GpuPoseDestination(poses.placements.first(), 0L, 0L),
            GpuPoseDestination(poses.placements.last(), 4 * vertexBytesPerTriangle, 3 * recordBytes),
        ), mixed.poseDestinations)
        assertEquals(3 * TriangleRecord.BYTES, mixed.geometries.last().layerOffset)

        val vertices = staging(mixed.vertexBytes).asFloatBuffer()
        val records = staging(mixed.recordBytes).asIntBuffer()
        for (word in 0 until vertices.capacity()) vertices.put(word, -9f)
        for (word in 0 until records.capacity()) records.put(word, -9)
        val recordOffsets = ArrayList<Long>()
        mixed.writeCpuUploads(
            vertices = { offset, size, write ->
                assertEquals(2 * vertexBytesPerTriangle, offset)
                assertEquals(2 * vertexBytesPerTriangle, size)
                val segment = vertices.slice((offset / Float.SIZE_BYTES).toInt(), (size / Float.SIZE_BYTES).toInt())
                write(segment)
                assertEquals(segment.capacity(), segment.position())
            },
            records = { offset, size, write ->
                recordOffsets.add(offset)
                val segment = records.slice((offset / Int.SIZE_BYTES).toInt(), (size / Int.SIZE_BYTES).toInt())
                write(segment)
                assertEquals(segment.capacity(), segment.position())
            },
        )
        assertEquals(listOf(2 * recordBytes, 5 * recordBytes), recordOffsets)
        val wordsPerTriangle = DirectMaterialBucket.FLOATS_PER_TRIANGLE
        assertEquals(-9f, vertices.get(0))
        assertEquals(1f, vertices.get(2 * wordsPerTriangle))
        assertEquals(-9f, vertices.get(4 * wordsPerTriangle))
        assertEquals(-9, records.get(0))
        assertEquals(Int.MIN_VALUE, records.get(2 * TriangleRecord.UINTS + TriangleRecord.TANGENT_WORD))
        assertEquals(-9, records.get(3 * TriangleRecord.UINTS))
        assertEquals(1, records.get(5 * TriangleRecord.UINTS))
        assertEquals(5, records.get(5 * TriangleRecord.UINTS + 6))
        groups.clear()
        assertNull(groups.pack(origin))
    }

    @Test
    fun particlesAndTintedVerticesReachTheRayQueryAlphaPath() {
        val sink = DirectFeatureSink()
        val particles = QuadParticleRenderState()
        val particleLayer = SingleQuadParticle.Layer.TRANSLUCENT
        val halfAlpha = 0x80FFFFFF.toInt()
        particles.add(particleLayer, 0f, 1f, 2f, 0f, 0f, 0f, 1f, 0.5f, 0f, 1f, 0f, 1f, halfAlpha, 0)
        sink.beginOwner()
        sink.particleLayer(particles, particleLayer, 2)
        val particleMesh = assertNotNull(sink.endOwner())

        sink.beginOwner()
        quad(sink.select(3, cutout = false), 1f, color = halfAlpha)
        val tintedMesh = assertNotNull(sink.endOwner())

        val origin = SectionPos.asLong(0, 0, 0)
        val groups = FeatureGeometryGroups()
        groups.addMesh(particleMesh, origin)
        groups.addMesh(tintedMesh, origin)
        val packet = assertNotNull(groups.pack(origin))
        val nonOpaque = packet.geometries.single()
        assertEquals(TerrainLayout.INDEXED_TEXTURE_FLAG, nonOpaque.flags)
        assertFalse(nonOpaque.opaque)
        val records = staging(packet.recordBytes).asIntBuffer()
        packet.writeRecords(records)
        val words = IntArray(records.capacity()) { records.get(it) }
        assertEquals(128f / 255f, TriangleRecord.unpackUnorm8(TriangleRecord.tint(words, 0), 3))
        assertEquals(2, words[TriangleRecord.TANGENT_WORD] and DirectFeatureSink.MATERIAL_INDEX_MASK)
        assertEquals(TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
            words[TriangleRecord.TANGENT_WORD] ushr DirectFeatureSink.MATERIAL_FLAGS_SHIFT)
        val tintedRecord = TriangleRecord.UINTS
        assertEquals(3, words[tintedRecord + TriangleRecord.TANGENT_WORD] and DirectFeatureSink.MATERIAL_INDEX_MASK)
        assertEquals(128f / 255f, TriangleRecord.unpackUnorm8(TriangleRecord.tint(words, tintedRecord), 3))
        assertEquals(3, words[tintedRecord + TriangleRecord.TANGENT_WORD] and DirectFeatureSink.MATERIAL_INDEX_MASK)
        assertEquals(TerrainLayout.VERTEX_ALPHA_FLAG,
            words[tintedRecord + TriangleRecord.TANGENT_WORD] ushr DirectFeatureSink.MATERIAL_FLAGS_SHIFT)
    }

    @Test
    fun stagingKeepsAllSharedQuadsAheadOfTheUnpairedTailPerMaterial() {
        val sink = DirectFeatureSink()
        val common = FeatureMaterial(textureIndex = 2, cutout = true)
        val accent = FeatureMaterial(textureIndex = 3, cutout = false)
        val near = capture(sink, common, accent)
        val far = capture(sink, common)
        val nearCommon = near.buckets.getValue(common)
        val nearAccent = near.buckets.getValue(accent)
        val farCommon = far.buckets.getValue(common)
        for (bucket in listOf(nearCommon, farCommon)) {
            assertEquals(1, bucket.quadCount)
            assertEquals(2, bucket.tailCount)
        }

        val origin = SectionPos.asLong(1, 0, 0)
        val sectionSize = SectionPos.SECTION_SIZE
        val groups = FeatureGeometryGroups()
        groups.addMesh(near, sectionSize, 0, 0)
        groups.addMesh(far, 2 * sectionSize, 0, 0)
        val packet = assertNotNull(groups.pack(origin))
        assertEquals(listOf(true, false), packet.geometries.map { it.opaque })
        assertEquals(listOf(2, 8), packet.geometries.map { it.triangleCount })
        assertEquals(listOf(1, 2), packet.geometries.map { it.quadCount })

        val positions = staging(packet.vertexBytes).asFloatBuffer()
        val records = staging(packet.recordBytes).asIntBuffer()
        packet.writeVertices(positions)
        packet.writeRecords(records)
        assertEquals(positions.capacity(), positions.position())
        assertEquals(records.capacity(), records.position())
        val firstVertexX = FloatArray(packet.triangleCount) { positions.get(it * DirectMaterialBucket.FLOATS_PER_TRIANGLE) }
        val shift = sectionSize.toFloat()
        assertContentEquals(floatArrayOf(7f, 8f, 1f, 2f, 1f + shift, 2f + shift, 4f, 5f, 4f + shift, 5f + shift), firstVertexX)

        val expectedRecords = nearAccent.quadRecords.copyOf(TriangleRecord.UINTS) +
            nearCommon.quadRecords.copyOf(TriangleRecord.UINTS) +
            farCommon.quadRecords.copyOf(TriangleRecord.UINTS) +
            nearCommon.tailRecords.copyOf(2 * TriangleRecord.UINTS) +
            farCommon.tailRecords.copyOf(2 * TriangleRecord.UINTS)
        assertContentEquals(expectedRecords, IntArray(records.capacity()) { records.get(it) })
        assertEquals(sectionSize + 1.0, packet.bounds.geometryBounds.minX)
        assertEquals(2 * sectionSize + 5.0, packet.bounds.geometryBounds.maxX)
    }

    @Test
    fun streamedOwnersStageTheSameRecordsAndAnchorRelativeVerticesAsSnapshots() {
        val sink = DirectFeatureSink()
        val section = SectionPos.SECTION_SIZE
        val origin = SectionPos.asLong(1, 0, 0)
        val stream = DirectFeatureStream().apply { begin(origin) }
        val snapshots = FeatureGeometryGroups()
        fun emit() {
            val consumer = sink.select(2, cutout = true)
            quad(consumer, 1f)
            quad(consumer, 4f, finalV = 0.5f)
        }
        for (x in listOf(-section, 2 * section)) {
            sink.beginOwner()
            emit()
            snapshots.addMesh(sink.endOwner(), x, section, -section)

            sink.beginOwner(stream, x, section, -section)
            emit()
            assertNull(sink.endOwner())
        }
        val groups = FeatureGeometryGroups().apply { addStream(stream) }
        val expected = assertNotNull(snapshots.pack(origin))
        val actual = assertNotNull(groups.pack(origin))
        assertEquals(expected.geometries, actual.geometries)
        assertEquals(expected.bounds.geometryBounds, actual.bounds.geometryBounds)
        assertEquals(expected.triangleCount, stream.triangleCount)
        fun vertices(packet: FeatureBuildPacket) = FloatArray(packet.vertexBytes.toInt() / Float.SIZE_BYTES).also {
            packet.writeVertices(java.nio.FloatBuffer.wrap(it))
        }
        fun records(packet: FeatureBuildPacket) = IntArray(packet.recordBytes.toInt() / Int.SIZE_BYTES).also {
            packet.writeRecords(java.nio.IntBuffer.wrap(it))
        }
        assertContentEquals(vertices(expected), vertices(actual))
        assertContentEquals(records(expected), records(actual))

        stream.discardTextures(intArrayOf(2))
        groups.clear()
        groups.addStream(stream)
        assertNull(groups.pack(origin))
    }

    private fun capture(sink: DirectFeatureSink, common: FeatureMaterial, accent: FeatureMaterial? = null): DirectFeatureMesh {
        sink.beginOwner()
        val commonConsumer = sink.select(common.textureIndex, common.cutout)
        quad(commonConsumer, 4f, finalV = 0.5f)
        quad(commonConsumer, 1f)
        if (accent != null) quad(sink.select(accent.textureIndex, accent.cutout), 7f)
        return assertNotNull(sink.endOwner())
    }

    private fun quad(consumer: VertexConsumer, x: Float, finalV: Float = 1f, color: Int = -1) {
        consumer.addVertex(x, 0f, 0f).setUv(0f, 0f).setColor(color)
        consumer.addVertex(x + 1f, 0f, 0f).setUv(1f, 0f).setColor(color)
        consumer.addVertex(x + 1f, 1f, 0f).setUv(1f, 1f).setColor(color)
        consumer.addVertex(x, 1f, 0f).setUv(0f, finalV).setColor(color)
    }

    private fun staging(bytes: Long): ByteBuffer = ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
}

internal fun FeatureBuildPacket.writeVertices(target: FloatBuffer) {
    val start = target.position()
    writeCpuUploads(
        vertices = { offset, size, write ->
            write(target.slice(start + Math.toIntExact(offset / Float.SIZE_BYTES), Math.toIntExact(size / Float.SIZE_BYTES)))
        },
        records = { _, _, _ -> },
    )
    target.position(start + Math.toIntExact(vertexBytes / Float.SIZE_BYTES))
}

internal fun FeatureBuildPacket.writeRecords(target: IntBuffer) {
    val start = target.position()
    writeCpuUploads(
        vertices = { _, _, _ -> },
        records = { offset, size, write ->
            write(target.slice(start + Math.toIntExact(offset / Int.SIZE_BYTES), Math.toIntExact(size / Int.SIZE_BYTES)))
        },
    )
    target.position(start + Math.toIntExact(recordBytes / Int.SIZE_BYTES))
}

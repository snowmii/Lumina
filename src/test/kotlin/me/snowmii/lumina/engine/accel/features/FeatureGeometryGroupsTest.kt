package me.snowmii.lumina.engine.accel.features

import com.mojang.blaze3d.vertex.VertexConsumer
import it.unimi.dsi.fastutil.longs.LongArrayList
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.features.DirectFeatureSink
import me.snowmii.lumina.engine.accel.features.DirectMaterialBucket
import me.snowmii.lumina.engine.accel.features.FeatureBuildPacket
import me.snowmii.lumina.engine.accel.features.FeatureGeometryGroups
import me.snowmii.lumina.engine.accel.features.FeatureMaterial
import me.snowmii.lumina.engine.accel.features.GpuPoseStream
import net.minecraft.client.model.geom.ModelPart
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
    fun movingPosedShapesKeepTheLayoutButSwappingOrAddingOneChangesIt() {
        fun cube(size: Float) = assertNotNull(GpuPoseStream.shapeForCube(ModelPart.Cube(0, 0, 0f, 0f, 0f,
            size, size, size, 0f, 0f, 0f, false, 64f, 64f, EnumSet.of(Direction.SOUTH)), null))
        val small = cube(2f)
        val large = cube(4f)
        val material = FeatureMaterial(2, cutout = false)
        fun layout(vararg placed: Pair<GpuPoseShape, Float>): FeatureLayout {
            val poses = GpuPoseStream()
            for ((shape, x) in placed) assertTrue(poses.addShape(shape, Matrix4f().translation(x, 0f, 0f), material, -1, 0f))
            return assertNotNull(FeatureGeometryGroups().apply { includePoses(poses) }.pack(0L)).layout
        }

        val walked = layout(small to 0f, large to 8f)
        assertEquals(walked, layout(small to 3f, large to 11f))
        assertFalse(walked == layout(large to 0f, small to 8f), "same counts, but each triangle now belongs to another shape")
        assertFalse(walked == layout(small to 0f, large to 8f, small to 16f))
    }

    @Test
    fun onlyTheSameOwnersInTheSameOrderRefit() {
        fun layout(vararg owners: Long) = FeatureLayout(emptyList(), emptyList(), LongArrayList(owners))
        assertTrue(layout(1, 2).canRefit(layout(1, 2)))
        assertFalse(layout(2, 1).canRefit(layout(1, 2)), "two mobs swapped places")
        assertFalse(FeatureLayout.EMPTY.canRefit(FeatureLayout.EMPTY), "particles have no owners")
    }

    @Test
    fun posedTrianglesReserveTailRecordsForCpuAndPoseWrites() {
        val cube = ModelPart.Cube(0, 0, 0f, 0f, 0f, 4f, 6f, 8f,
            0f, 0f, 0f, false, 64f, 64f, EnumSet.of(Direction.SOUTH))
        val poses = GpuPoseStream()
        val origin = SectionPos.asLong(1, 0, 0)
        val originX = SectionPos.SECTION_SIZE
        val shape = assertNotNull(GpuPoseStream.shapeForCube(cube, null))
        assertTrue(poses.addShape(shape, Matrix4f().translation(8f, 0f, 0f),
            FeatureMaterial(2, cutout = false), -1, 0f))
        assertTrue(poses.addShape(shape, Matrix4f().translation(16f, 0f, 0f),
            FeatureMaterial(3, cutout = true), -1, 0f))
        val groups = FeatureGeometryGroups().apply { includePoses(poses) }
        val posed = assertNotNull(groups.pack(origin))
        assertEquals(origin, posed.origin)
        assertEquals(listOf(2, 2), posed.geometries.map { it.triangleCount })
        assertEquals(listOf(true, false), posed.geometries.map { it.opaque })
        posed.writeCpuUploads(
            vertices = { _, _, _ -> error("Pose-only packet uploaded CPU vertices") },
            records = { _, _, _ -> error("Pose-only packet uploaded CPU records") },
        )

        val cutout = FeatureMaterial(4, cutout = true)
        groups.addStream(DirectFeatureSink().ownerStream(originX, 0, 0) { quad(select(cutout), 1f) })
        val mixed = assertNotNull(groups.pack(origin))
        val vertexBytesPerTriangle = TerrainLayout.VERTICES_PER_TRIANGLE * TerrainLayout.VERTEX_BYTES
        val poseVertices = mixed.posePlans.map {
            it.baseVertexOffset until it.baseVertexOffset + it.bucket.triangleCount * vertexBytesPerTriangle
        }
        val poseRecords = mixed.posePlans.map {
            it.baseRecordOffset until it.baseRecordOffset + it.bucket.triangleCount.toLong() * TriangleRecord.BYTES
        }
        val cpuVertices = ArrayList<LongRange>()
        val cpuRecords = ArrayList<LongRange>()
        mixed.writeCpuUploads(
            vertices = { offset, size, write ->
                cpuVertices += offset until offset + size
                write(staging(size).asFloatBuffer())
            },
            records = { offset, size, write ->
                cpuRecords += offset until offset + size
                write(staging(size).asIntBuffer())
            },
        )
        assertWritesTileBuffer(mixed.vertexBytes, cpuVertices + poseVertices)
        assertWritesTileBuffer(mixed.recordBytes, cpuRecords + poseRecords)
        groups.clear()
        assertNull(groups.pack(origin))
    }

    @Test
    fun particlesAndTintedVerticesReachTheRayQueryAlphaPath() {
        val sink = DirectFeatureSink()
        val poses = GpuPoseStream()
        val halfAlpha = 0x80FFFFFF.toInt()
        val packedParticleMat = TriangleRecord.featureMaterialBits(2,
            TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG)
        sink.ownerStream(placements = poses) {
            addParticle(0f, 1f, 2f, 0.5f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, packedParticleMat, halfAlpha, 0f)
        }
        val tintedMesh = sink.ownerStream { quad(select(FeatureMaterial(3, false)), 1f, color = halfAlpha) }

        val origin = SectionPos.asLong(0, 0, 0)
        val groups = FeatureGeometryGroups()
        groups.addStream(tintedMesh)
        groups.includeParticles(poses.particles)
        val packet = assertNotNull(groups.pack(origin))
        val nonOpaque = packet.geometries.single()
        assertEquals(TerrainLayout.INDEXED_TEXTURE_FLAG, nonOpaque.flags)
        assertFalse(nonOpaque.opaque)
        assertEquals(4, nonOpaque.triangleCount)
        val particlePlan = assertNotNull(packet.particlePlan)
        assertEquals(1, particlePlan.bucket.count)
        assertEquals(128, (particlePlan.bucket.tints[0] ushr 24) and 0xFF)
        assertEquals(2, TriangleRecord.featureTextureIndex(particlePlan.bucket.packedMaterials[0]))
        assertEquals(TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
            TriangleRecord.featureMaterialFlags(particlePlan.bucket.packedMaterials[0]))
        val cpuRecordBytes = TriangleRecord.BYTES.toLong()
        assertEquals(cpuRecordBytes, particlePlan.baseRecordOffset)
        val records = staging(cpuRecordBytes).asIntBuffer()
        packet.writeCpuUploads(
            vertices = { _, _, _ -> },
            records = { _, _, write -> write(records) },
        )
        val words = IntArray(records.capacity()) { records.get(it) }
        assertEquals(3, TriangleRecord.featureTextureIndex(TriangleRecord.flags(words, 0)))
        assertEquals(128, (TriangleRecord.tint(words, 0) ushr 24) and 0xFF)
        assertEquals(TerrainLayout.VERTEX_ALPHA_FLAG,
            TriangleRecord.featureMaterialFlags(TriangleRecord.flags(words, 0)))
    }

    @Test
    fun stagingKeepsAllSharedQuadsAheadOfTheUnpairedTailPerMaterial() {
        val sink = DirectFeatureSink()
        val common = FeatureMaterial(textureIndex = 2, cutout = true)
        val accent = FeatureMaterial(textureIndex = 3, cutout = false)
        val sectionSize = SectionPos.SECTION_SIZE
        val near = capture(sink, sectionSize, common, accent)
        val far = capture(sink, 2 * sectionSize, common)
        val nearCommon = near.nonOpaque
        val nearAccent = near.opaque
        val farCommon = far.nonOpaque
        for (bucket in listOf(nearCommon, farCommon)) {
            assertEquals(1, bucket.quadCount)
            assertEquals(2, bucket.tailCount)
        }

        val origin = SectionPos.asLong(1, 0, 0)
        val groups = FeatureGeometryGroups()
        groups.addStream(near)
        groups.addStream(far)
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

        val expectedRecords = nearAccent.quadRecords.copyOf(nearAccent.quadCount * TriangleRecord.UINTS) +
            nearCommon.quadRecords.copyOf(nearCommon.quadCount * TriangleRecord.UINTS) +
            farCommon.quadRecords.copyOf(farCommon.quadCount * TriangleRecord.UINTS) +
            nearCommon.tailRecords.copyOf(nearCommon.tailCount * TriangleRecord.UINTS) +
            farCommon.tailRecords.copyOf(farCommon.tailCount * TriangleRecord.UINTS)
        assertContentEquals(expectedRecords, IntArray(records.capacity()) { records.get(it) })
    }

    private fun capture(
        sink: DirectFeatureSink, x: Int, common: FeatureMaterial, accent: FeatureMaterial? = null,
    ) = sink.ownerStream(x) {
        val commonConsumer = select(FeatureMaterial(common.textureIndex, common.cutout))
        quad(commonConsumer, 4f, finalV = 0.5f)
        quad(commonConsumer, 1f)
        if (accent != null) quad(select(FeatureMaterial(accent.textureIndex, accent.cutout)), 7f)
    }

    private fun quad(consumer: VertexConsumer, x: Float, finalV: Float = 1f, color: Int = -1) {
        consumer.addVertex(x, 0f, 0f).setUv(0f, 0f).setColor(color)
        consumer.addVertex(x + 1f, 0f, 0f).setUv(1f, 0f).setColor(color)
        consumer.addVertex(x + 1f, 1f, 0f).setUv(1f, 1f).setColor(color)
        consumer.addVertex(x, 1f, 0f).setUv(0f, finalV).setColor(color)
    }

    private fun assertWritesTileBuffer(bytes: Long, ranges: List<LongRange>) {
        val sorted = ranges.filterNot { it.isEmpty() }.sortedBy { it.first }
        var next = 0L
        for (range in sorted) {
            assertEquals(next, range.first, "writes overlap or leave a gap: $sorted")
            next = range.last + 1
        }
        assertEquals(bytes, next)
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

package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.LongArrayList
import me.snowmii.lumina.engine.accel.BlasKind
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.engine.accel.terrain.SectionBuildPacket
import me.snowmii.lumina.engine.gi.SectionLights
import net.minecraft.core.SectionPos
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * What a refit keeps: the per-geometry triangle counts, the posed shape behind every posed triangle, and the objects
 * that drew them in order. Equal counts alone can hide a particle that died and one born elsewhere, or two mobs that
 * swapped places, and a refit stretched across that gap slows every ray until the next rebuild.
 */
internal data class FeatureLayout(
    val geometries: List<BlasGeometry>,
    val posedShapes: List<GpuPoseShape?>,
    /** Block positions and entity ids in capture order; null when the triangles have no known owners (particles). */
    val owners: LongArrayList? = null,
) {
    fun canRefit(previous: FeatureLayout): Boolean = owners != null && this == previous

    companion object {
        val EMPTY = FeatureLayout(emptyList(), emptyList())
    }
}

internal class FeatureBuildPacket(
    val layout: FeatureLayout,
    val triangleCount: Int,
    val posePlans: List<GpuPoseBucketPlan>,
    val particlePlan: GpuParticlePlan?,
    private val source: FeatureGeometryGroups,
    val origin: Long,
) {
    val geometries: List<BlasGeometry> get() = layout.geometries
    val vertexBytes = TerrainLayout.TRIANGLE_VERTEX_BYTES * triangleCount
    val recordBytes = geometries.sumOf(BlasGeometry::recordBytes)

    fun writeCpuUploads(
        vertices: (offset: Long, size: Long, write: (FloatBuffer) -> Unit) -> Unit,
        records: (offset: Long, size: Long, write: (IntBuffer) -> Unit) -> Unit,
    ) = source.writeCpuUploads(this, vertices, records)

    /** Stages a still section, which the CPU writes whole, as a packet for the section landing step. */
    fun stageStill(key: Long, lights: SectionLights): SectionBuildPacket {
        check(posePlans.isEmpty() && particlePlan == null) { "still sections have no GPU-expanded geometry" }
        return SectionBuildPacket.stage(key, BlasKind.STATIC_FEATURE, geometries, recordBytes, vertexBytes, emitters = source.emitters(),
            lights = lights) { records, positions ->
            writeCpuUploads(
                vertices = { offset, size, write -> write(view(positions, offset, size).asFloatBuffer()) },
                records = { offset, size, write -> write(view(records, offset, size).asIntBuffer()) },
            )
        }
    }

    private fun view(buffer: ByteBuffer, offset: Long, size: Long): ByteBuffer =
        buffer.slice(Math.toIntExact(offset), Math.toIntExact(size)).order(ByteOrder.LITTLE_ENDIAN)
}

internal class FeatureGeometryGroups {
    private class StreamPart(
        val stream: DirectFeatureStream,
        val bucket: DirectMaterialBucket,
    )

    private class MaterialParts(val opaque: Boolean) {
        val parts = ArrayList<StreamPart>(2)
        var poseBucket: GpuPoseBucket? = null
        var particleBucket: GpuParticleBucket? = null
        var quadCount = 0
        var tailCount = 0

        val cpuTriangles: Int get() = quadCount * TRIANGLES_PER_QUAD + tailCount
        val poseTriangleCount: Int get() = poseBucket?.triangleCount ?: 0
        val particleTriangleCount: Int get() = particleBucket?.triangleCount ?: 0
        val triangleCount: Int get() = cpuTriangles + poseTriangleCount + particleTriangleCount
        val isEmpty: Boolean get() = triangleCount == 0
        val cpuRecordBytes: Long get() = (quadCount.toLong() + tailCount) * TriangleRecord.BYTES
        val poseRecordBytes: Long get() = poseTriangleCount.toLong() * TriangleRecord.BYTES
        val recordBytes: Long get() = cpuRecordBytes + poseRecordBytes + particleTriangleCount.toLong() * TriangleRecord.BYTES

        fun clear() {
            parts.clear()
            poseBucket = null
            particleBucket = null
            quadCount = 0
            tailCount = 0
        }
    }

    private val opaqueGroup = MaterialParts(opaque = true)
    private val nonOpaqueGroup = MaterialParts(opaque = false)
    private val activeGroups = listOf(opaqueGroup, nonOpaqueGroup)
    var owners: LongArrayList? = null

    fun clear() {
        owners = null
        if (opaqueGroup.isEmpty && nonOpaqueGroup.isEmpty) return
        opaqueGroup.clear()
        nonOpaqueGroup.clear()
    }

    fun addStream(stream: DirectFeatureStream) {
        if (stream.triangleCount == 0) return
        addBucket(opaqueGroup, stream, stream.opaque)
        addBucket(nonOpaqueGroup, stream, stream.nonOpaque)
    }

    private fun addBucket(group: MaterialParts, stream: DirectFeatureStream, bucket: DirectMaterialBucket) {
        if (bucket.isEmpty) return
        group.parts.add(StreamPart(stream, bucket))
        group.quadCount += bucket.quadCount
        group.tailCount += bucket.tailCount
    }

    fun includePoses(stream: GpuPoseStream) {
        if (stream.opaque.count > 0) opaqueGroup.poseBucket = stream.opaque
        if (stream.nonOpaque.count > 0) nonOpaqueGroup.poseBucket = stream.nonOpaque
    }

    fun includeParticles(particles: GpuParticleBucket) {
        if (particles.count > 0) nonOpaqueGroup.particleBucket = particles
    }

    fun pack(origin: Long): FeatureBuildPacket? {
        if (opaqueGroup.isEmpty && nonOpaqueGroup.isEmpty) return null
        val geometries = ArrayList<BlasGeometry>(2)
        val posePlans = ArrayList<GpuPoseBucketPlan>(2)
        var particlePlan: GpuParticlePlan? = null
        var triangles = 0
        var recordBase = 0L
        for (group in activeGroups) {
            if (group.isEmpty) continue
            geometries.add(
                BlasGeometry(
                    group.triangleCount, group.opaque, group.quadCount,
                    TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, TerrainLayout.INDEXED_TEXTURE_FLAG,
                ),
            )
            group.poseBucket?.let { bucket ->
                posePlans.add(
                    GpuPoseBucketPlan(
                        bucket = bucket,
                        baseVertexOffset = (triangles + group.cpuTriangles).toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                        baseRecordOffset = recordBase + group.cpuRecordBytes,
                    ),
                )
            }
            group.particleBucket?.let { bucket ->
                particlePlan = GpuParticlePlan(
                    bucket = bucket,
                    baseVertexOffset = (triangles + group.cpuTriangles + group.poseTriangleCount).toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                    baseRecordOffset = recordBase + group.cpuRecordBytes + group.poseRecordBytes,
                )
            }
            triangles += group.triangleCount
            recordBase += group.recordBytes
        }
        val posedShapes = posePlans.flatMap { it.bucket.shapes.asList().subList(0, it.bucket.count) }
        val layout = FeatureLayout(geometries, posedShapes, owners?.let(::LongArrayList))
        return FeatureBuildPacket(layout, triangles, posePlans, particlePlan, this, origin)
    }

    private fun writeGroupVertices(target: FloatBuffer, group: MaterialParts, origin: Long) {
        val x = blockCoord(SectionPos.x(origin))
        val y = blockCoord(SectionPos.y(origin))
        val z = blockCoord(SectionPos.z(origin))
        for (i in 0 until group.parts.size) {
            val part = group.parts[i]
            val bucket = part.bucket
            val size = bucket.quadCount * DirectMaterialBucket.FLOATS_PER_QUAD
            writePositions(target, bucket.quadVertices, size, part.stream, x, y, z)
        }
        for (i in 0 until group.parts.size) {
            val part = group.parts[i]
            val bucket = part.bucket
            val size = bucket.tailCount * DirectMaterialBucket.FLOATS_PER_TRIANGLE
            writePositions(target, bucket.tailVertices, size, part.stream, x, y, z)
        }
    }

    fun writeCpuUploads(
        packet: FeatureBuildPacket,
        vertices: (offset: Long, size: Long, write: (FloatBuffer) -> Unit) -> Unit,
        records: (offset: Long, size: Long, write: (IntBuffer) -> Unit) -> Unit,
    ) {
        var vertexBase = 0L
        var recordBase = 0L
        for (group in activeGroups) {
            if (group.cpuTriangles > 0) {
                vertices(vertexBase, group.cpuTriangles * TerrainLayout.TRIANGLE_VERTEX_BYTES) {
                    writeGroupVertices(
                        it,
                        group,
                        packet.origin,
                    )
                }
                records(recordBase, group.cpuRecordBytes) { writeGroupRecords(it, group) }
            }
            vertexBase += group.triangleCount * TerrainLayout.TRIANGLE_VERTEX_BYTES
            recordBase += group.recordBytes
        }
    }

    private fun writeGroupRecords(target: IntBuffer, group: MaterialParts) =
        forEachRecordRun(group) { records, count -> target.put(records, 0, count * TriangleRecord.UINTS) }

    /** The CPU-written records of every group, in the order [writeCpuUploads] lays them out. */
    private inline fun forEachRecordRun(group: MaterialParts, visit: (records: IntArray, count: Int) -> Unit) {
        for (part in group.parts) part.bucket.let { if (it.quadCount > 0) visit(it.quadRecords, it.quadCount) }
        for (part in group.parts) part.bucket.let { if (it.tailCount > 0) visit(it.tailRecords, it.tailCount) }
    }

    /** Record index and emission word of every glowing CPU-written record, in pairs. */
    fun emitters(): IntArray {
        val pairs = IntArrayList()
        var recordBase = 0
        for (group in activeGroups) {
            var record = recordBase
            forEachRecordRun(group) { records, count ->
                for (index in 0 until count) {
                    val base = index * TriangleRecord.UINTS
                    if (TriangleRecord.emitterOrdinal(records, base) == 0) continue
                    pairs.add(record + index)
                    pairs.add(TriangleRecord.emissionWord(records, base))
                }
                record += count
            }
            recordBase += Math.toIntExact(group.recordBytes / TriangleRecord.BYTES)
        }
        return pairs.toIntArray()
    }

    private fun writePositions(
        target: FloatBuffer, positions: FloatArray, size: Int, stream: DirectFeatureStream,
        originX: Int, originY: Int, originZ: Int,
    ) {
        if (size == 0) return
        val x = (stream.originX - originX).toFloat()
        val y = (stream.originY - originY).toFloat()
        val z = (stream.originZ - originZ).toFloat()
        if (x == 0f && y == 0f && z == 0f) {
            target.put(positions, 0, size)
            return
        }
        for (index in 0 until size step POSITION_COMPONENTS) {
            target.put(positions[index] + x)
            target.put(positions[index + 1] + y)
            target.put(positions[index + 2] + z)
        }
    }

    private companion object {
        fun blockCoord(section: Int): Int = SectionPos.sectionToBlockCoord(section)
    }
}

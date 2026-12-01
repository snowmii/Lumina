package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.DirectMaterialBucket
import me.snowmii.lumina.engine.geometry.GpuParticleBucket
import me.snowmii.lumina.engine.geometry.GpuPoseBucket
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import net.minecraft.world.phys.AABB
import java.nio.FloatBuffer
import java.nio.IntBuffer

/** Views the grouped owner data until the source is cleared. */
internal class FeatureBuildPacket(
    val geometries: List<BlasGeometry>,
    val bounds: AccelDebugBlas,
    val posePlans: List<GpuPoseBucketPlan>,
    val particlePlan: GpuParticlePlan?,
    private val source: FeatureGeometryGroups,
    val origin: Long,
) {
    val triangleCount = bounds.triangleCount
    val vertexBytes = TerrainLayout.VERTEX_BYTES * TerrainLayout.VERTICES_PER_TRIANGLE * triangleCount
    val recordBytes = geometries.sumOf(BlasGeometry::recordBytes)

    fun writeCpuUploads(
        vertices: (offset: Long, size: Long, write: (FloatBuffer) -> Unit) -> Unit,
        records: (offset: Long, size: Long, write: (IntBuffer) -> Unit) -> Unit,
    ) = source.writeCpuUploads(this, vertices, records)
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
    private var minX = Double.POSITIVE_INFINITY
    private var minY = Double.POSITIVE_INFINITY
    private var minZ = Double.POSITIVE_INFINITY
    private var maxX = Double.NEGATIVE_INFINITY
    private var maxY = Double.NEGATIVE_INFINITY
    private var maxZ = Double.NEGATIVE_INFINITY
    private var computePoseBounds = false

    fun clear() {
        if (opaqueGroup.isEmpty && nonOpaqueGroup.isEmpty) return
        opaqueGroup.clear()
        nonOpaqueGroup.clear()
        minX = Double.POSITIVE_INFINITY
        minY = Double.POSITIVE_INFINITY
        minZ = Double.POSITIVE_INFINITY
        maxX = Double.NEGATIVE_INFINITY
        maxY = Double.NEGATIVE_INFINITY
        maxZ = Double.NEGATIVE_INFINITY
        computePoseBounds = false
    }

    fun addStream(stream: DirectFeatureStream) {
        if (stream.triangleCount == 0) return
        addBucket(opaqueGroup, stream, stream.opaque)
        addBucket(nonOpaqueGroup, stream, stream.nonOpaque)
        val bounds = stream.bounds()
        minX = minOf(minX, stream.originX + bounds.minX)
        minY = minOf(minY, stream.originY + bounds.minY)
        minZ = minOf(minZ, stream.originZ + bounds.minZ)
        maxX = maxOf(maxX, stream.originX + bounds.maxX)
        maxY = maxOf(maxY, stream.originY + bounds.maxY)
        maxZ = maxOf(maxZ, stream.originZ + bounds.maxZ)
    }

    private fun addBucket(group: MaterialParts, stream: DirectFeatureStream, bucket: DirectMaterialBucket) {
        if (bucket.isEmpty) return
        group.parts.add(StreamPart(stream, bucket))
        group.quadCount += bucket.quadCount
        group.tailCount += bucket.tailCount
    }

    fun includePoses(stream: GpuPoseStream, computeBounds: Boolean = false) {
        computePoseBounds = computeBounds
        if (stream.opaque.count > 0) opaqueGroup.poseBucket = stream.opaque
        if (stream.nonOpaque.count > 0) nonOpaqueGroup.poseBucket = stream.nonOpaque
        if (stream.particles.count > 0) nonOpaqueGroup.particleBucket = stream.particles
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
            geometries.add(BlasGeometry(group.triangleCount, group.opaque, group.quadCount,
                TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, TerrainLayout.INDEXED_TEXTURE_FLAG))
            group.poseBucket?.let { bucket ->
                posePlans.add(GpuPoseBucketPlan(
                    bucket = bucket,
                    baseVertexOffset = (triangles + group.cpuTriangles).toLong() * TRIANGLE_VERTEX_BYTES,
                    baseRecordOffset = recordBase + group.cpuRecordBytes,
                ))
            }
            group.particleBucket?.let { bucket ->
                particlePlan = GpuParticlePlan(
                    bucket = bucket,
                    baseVertexOffset = (triangles + group.cpuTriangles + group.poseTriangleCount).toLong() * TRIANGLE_VERTEX_BYTES,
                    baseRecordOffset = recordBase + group.cpuRecordBytes + group.poseRecordBytes,
                )
            }
            triangles += group.triangleCount
            recordBase += group.recordBytes
        }
        val x = blockCoord(SectionPos.x(origin))
        val y = blockCoord(SectionPos.y(origin))
        val z = blockCoord(SectionPos.z(origin))
        var bMinX = minX
        var bMinY = minY
        var bMinZ = minZ
        var bMaxX = maxX
        var bMaxY = maxY
        var bMaxZ = maxZ
        if (computePoseBounds) {
            val extend = { x0: Double, y0: Double, z0: Double, x1: Double, y1: Double, z1: Double ->
                bMinX = minOf(bMinX, x0); bMinY = minOf(bMinY, y0); bMinZ = minOf(bMinZ, z0)
                bMaxX = maxOf(bMaxX, x1); bMaxY = maxOf(bMaxY, y1); bMaxZ = maxOf(bMaxZ, z1)
            }
            for (group in activeGroups) {
                group.poseBucket?.let { for (i in 0 until it.count) it.includeBounds(i, x, y, z, extend) }
                group.particleBucket?.let { for (i in 0 until it.count) it.includeBounds(i, x, y, z, extend) }
            }
        }
        val geometryBounds = if (bMinX <= bMaxX) AABB(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ)
            else AABB(x.toDouble(), y.toDouble(), z.toDouble(),
                (x + SECTION_BLOCK_SIZE).toDouble(), (y + SECTION_BLOCK_SIZE).toDouble(), (z + SECTION_BLOCK_SIZE).toDouble())
        val bounds = AccelDebugBlas(x, y, z, x + SECTION_BLOCK_SIZE, y + SECTION_BLOCK_SIZE, z + SECTION_BLOCK_SIZE,
            triangles, geometryBounds = geometryBounds)
        return FeatureBuildPacket(geometries, bounds, posePlans, particlePlan, this, origin)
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
                vertices(vertexBase, group.cpuTriangles * TRIANGLE_VERTEX_BYTES) { writeGroupVertices(it, group, packet.origin) }
                records(recordBase, group.cpuRecordBytes) { writeGroupRecords(it, group) }
            }
            vertexBase += group.triangleCount * TRIANGLE_VERTEX_BYTES
            recordBase += group.recordBytes
        }
    }

    private fun writeGroupRecords(target: IntBuffer, group: MaterialParts) {
        for (i in 0 until group.parts.size) {
            val part = group.parts[i]
            writeRecords(target, part.bucket.quadRecords, part.bucket.quadCount)
        }
        for (i in 0 until group.parts.size) {
            val part = group.parts[i]
            writeRecords(target, part.bucket.tailRecords, part.bucket.tailCount)
        }
    }

    private fun writeRecords(target: IntBuffer, records: IntArray, count: Int) {
        if (count == 0) return
        target.put(records, 0, count * TriangleRecord.UINTS)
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
        const val POSITION_COMPONENTS = 3
        const val TRIANGLES_PER_QUAD = DirectMaterialBucket.FLOATS_PER_QUAD / DirectMaterialBucket.FLOATS_PER_TRIANGLE
        const val TRIANGLE_VERTEX_BYTES = TerrainLayout.VERTEX_BYTES * TerrainLayout.VERTICES_PER_TRIANGLE

        fun blockCoord(section: Int): Int = SectionPos.sectionToBlockCoord(section)
    }
}

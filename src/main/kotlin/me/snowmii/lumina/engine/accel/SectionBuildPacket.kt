package me.snowmii.lumina.engine.accel

import net.minecraft.world.phys.AABB

internal const val SECTION_BLOCK_SIZE = 16
internal const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
private const val VERTEX_FLOATS_PER_TRIANGLE = 9
private const val POSITION_COMPONENTS = 3

internal fun budgetAligned(size: Long, alignment: Long): Long =
    (size + alignment - 1L) and -alignment

internal fun computeSectionDebugBounds(
    sectionX: Int,
    sectionY: Int,
    sectionZ: Int,
    triangleCount: Int,
    triangleVertices: FloatArray = FloatArray(0),
): AccelDebugBlas {
    val minX = sectionX * SECTION_BLOCK_SIZE
    val minY = sectionY * SECTION_BLOCK_SIZE
    val minZ = sectionZ * SECTION_BLOCK_SIZE
    val completeTriangles = minOf(triangleCount, triangleVertices.size / VERTEX_FLOATS_PER_TRIANGLE)
    val vertexFloats = completeTriangles * VERTEX_FLOATS_PER_TRIANGLE
    val geometryBounds = if (vertexFloats > 0) {
        var localMinX = triangleVertices[0]
        var localMinY = triangleVertices[1]
        var localMinZ = triangleVertices[2]
        var localMaxX = localMinX
        var localMaxY = localMinY
        var localMaxZ = localMinZ
        for (offset in POSITION_COMPONENTS until vertexFloats step POSITION_COMPONENTS) {
            val x = triangleVertices[offset]
            val y = triangleVertices[offset + 1]
            val z = triangleVertices[offset + 2]
            localMinX = minOf(localMinX, x)
            localMinY = minOf(localMinY, y)
            localMinZ = minOf(localMinZ, z)
            localMaxX = maxOf(localMaxX, x)
            localMaxY = maxOf(localMaxY, y)
            localMaxZ = maxOf(localMaxZ, z)
        }
        AABB(
            minX + localMinX.toDouble(), minY + localMinY.toDouble(), minZ + localMinZ.toDouble(),
            minX + localMaxX.toDouble(), minY + localMaxY.toDouble(), minZ + localMaxZ.toDouble(),
        )
    } else {
        AABB(
            minX.toDouble(), minY.toDouble(), minZ.toDouble(),
            (minX + SECTION_BLOCK_SIZE).toDouble(),
            (minY + SECTION_BLOCK_SIZE).toDouble(),
            (minZ + SECTION_BLOCK_SIZE).toDouble(),
        )
    }
    return AccelDebugBlas(
        minBlockX = minX,
        minBlockY = minY,
        minBlockZ = minZ,
        maxBlockX = minX + SECTION_BLOCK_SIZE,
        maxBlockY = minY + SECTION_BLOCK_SIZE,
        maxBlockZ = minZ + SECTION_BLOCK_SIZE,
        triangleCount = triangleCount,
        triangleVertices = triangleVertices,
        geometryBounds = geometryBounds,
    )
}

internal data class BlasSizing(val scratchBytes: Long, val storageBytes: Long, val micromapStorageBytes: Long = 0L) {
    companion object { val EMPTY = BlasSizing(0L, 0L) }
}

internal data class SectionBuildPacket(
    val key: Long,
    val epoch: Long,
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    val accel: SectionAccelArrays,
    val prepared: PreparedBlas,
    val sourceRevision: Long,
    val revision: Int,
    val sizing: BlasSizing = BlasSizing.EMPTY,
    val cost: AccelerationBuildCost = AccelerationBuildCost.EMPTY,
    val debugBounds: AccelDebugBlas = computeSectionDebugBounds(sectionX, sectionY, sectionZ, prepared.triangleCount, prepared.vertices),
    val incarnation: Long = 0L,
    val opacity: OpacityMicromapData = OpacityMicromapData.EMPTY,
)

internal data class AccelerationBuildCost(
    val triangles: Int,
    val stagingBytes: Long,
    val expandedVertexBytes: Long,
    val metadataBytes: Long,
    val accelerationStorageBytes: Long,
    val instanceBytes: Long,
    val scratchBytes: Long,
) {
    val transientBytes: Long
        get() = stagingBytes + expandedVertexBytes + metadataBytes + accelerationStorageBytes + instanceBytes + scratchBytes

    companion object { val EMPTY = AccelerationBuildCost(0, 0L, 0L, 0L, 0L, 0L, 0L) }
}

internal class AccelerationBuildPlanner(
    private val maxBuilds: Int,
    private val maxTriangles: Int,
    private val maxTransientBytes: Long,
) {
    var builds: Int = 0
        private set
    var triangles: Int = 0
        private set
    var transientBytes: Long = 0L
        private set

    fun reserveTransient(bytes: Long): Boolean {
        require(bytes >= 0L)
        if (transientBytes > maxTransientBytes - bytes) return false
        transientBytes += bytes
        return true
    }

    fun admit(cost: AccelerationBuildCost, buildCount: Int = 1): Boolean {
        require(buildCount >= 0)
        if (maxBuilds <= 0 && buildCount > 0) return false
        if (builds > 0 && (builds + buildCount > maxBuilds || triangles.toLong() + cost.triangles > maxTriangles) ||
            transientBytes > maxTransientBytes - cost.transientBytes) return false
        builds += buildCount
        triangles += cost.triangles
        transientBytes += cost.transientBytes
        return true
    }
}

package me.snowmii.lumina.engine.geometry

import me.snowmii.lumina.engine.accel.TerrainLayout
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.world.phys.AABB
import org.joml.Matrix4fc
import java.util.WeakHashMap
import kotlin.math.abs

internal class GpuPoseShape private constructor(val faces: IntArray, val bounds: AABB) {
    val faceCount = faces.size / FACE_WORDS

    companion object {
        const val MAX_FACES = 6
        const val CORNERS = 4
        const val POSITION_WORDS = CORNERS * 3
        const val FACE_WORDS = POSITION_WORDS + CORNERS

        fun capture(cube: ModelPart.Cube): GpuPoseShape? {
            val polygons = cube.polygons
            if (polygons.isEmpty() || polygons.size > MAX_FACES) return null
            val words = IntArray(polygons.size * FACE_WORDS)
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var minZ = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            var maxZ = Float.NEGATIVE_INFINITY
            for ((face, polygon) in polygons.withIndex()) {
                val vertices = polygon.vertices()
                if (vertices.size != CORNERS) return null
                for ((corner, vertex) in vertices.withIndex()) {
                    val x = vertex.worldX()
                    val y = vertex.worldY()
                    val z = vertex.worldZ()
                    val u = vertex.u()
                    val v = vertex.v()
                    if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !u.isFinite() || !v.isFinite()) return null
                    val faceBase = face * FACE_WORDS
                    val positionBase = faceBase + corner * 3
                    words[positionBase] = x.toRawBits()
                    words[positionBase + 1] = y.toRawBits()
                    words[positionBase + 2] = z.toRawBits()
                    words[faceBase + POSITION_WORDS + corner] =
                        TriangleRecord.packUv(u.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
                    minX = minOf(minX, x)
                    minY = minOf(minY, y)
                    minZ = minOf(minZ, z)
                    maxX = maxOf(maxX, x)
                    maxY = maxOf(maxY, y)
                    maxZ = maxOf(maxZ, z)
                }
            }
            return GpuPoseShape(words,
                AABB(minX.toDouble(), minY.toDouble(), minZ.toDouble(), maxX.toDouble(), maxY.toDouble(), maxZ.toDouble()))
        }
    }
}

internal class GpuPosePlacement(
    val shape: GpuPoseShape, val transform: FloatArray, val ownerX: Int, val ownerY: Int, val ownerZ: Int,
    val material: FeatureMaterial, val tint: Int, val emission: Float,
) {
    val triangleCount get() = shape.faceCount * 2

    val bounds: AABB
        get() {
            val local = shape.bounds
            val cx = (local.minX + local.maxX) * 0.5
            val cy = (local.minY + local.maxY) * 0.5
            val cz = (local.minZ + local.maxZ) * 0.5
            val rx = local.maxX - cx
            val ry = local.maxY - cy
            val rz = local.maxZ - cz
            fun center(row: Int) = transform[row] * cx + transform[row + 1] * cy + transform[row + 2] * cz +
                transform[row + 3]
            fun radius(row: Int) = abs(transform[row]) * rx + abs(transform[row + 1]) * ry + abs(transform[row + 2]) * rz
            val x = ownerX + center(0)
            val y = ownerY + center(4)
            val z = ownerZ + center(8)
            val dx = radius(0)
            val dy = radius(4)
            val dz = radius(8)
            return AABB(x - dx, y - dy, z - dz, x + dx, y + dy, z + dz)
        }

    fun sameGeometry(other: GpuPosePlacement): Boolean =
        shape === other.shape && ownerX == other.ownerX && ownerY == other.ownerY && ownerZ == other.ownerZ &&
            material == other.material && tint == other.tint && emission.toRawBits() == other.emission.toRawBits() &&
            transform.contentEquals(other.transform)
}

internal class GpuPoseStream {
    private val captured = ArrayList<GpuPosePlacement>()
    val placements: List<GpuPosePlacement> get() = captured
    var triangleCount = 0
        private set

    fun add(
        cube: ModelPart.Cube, transform: Matrix4fc, ownerX: Int, ownerY: Int, ownerZ: Int,
        material: FeatureMaterial, tint: Int, emission: Float,
    ): Boolean {
        if (material.layers != null || material.flags and TerrainLayout.PARTICLE_FLAG != 0) return false
        if (transform.properties() and Matrix4fc.PROPERTY_AFFINE.toInt() == 0) return false
        val shape = shapes[cube] ?: (GpuPoseShape.capture(cube) ?: return false).also { shapes[cube] = it }
        val affine = floatArrayOf(
            transform.m00(), transform.m10(), transform.m20(), transform.m30(),
            transform.m01(), transform.m11(), transform.m21(), transform.m31(),
            transform.m02(), transform.m12(), transform.m22(), transform.m32(),
        )
        if (affine.any { !it.isFinite() } || !emission.isFinite()) return false
        val placement = GpuPosePlacement(shape, affine, ownerX, ownerY, ownerZ, material, tint, emission)
        captured.add(placement)
        triangleCount += placement.triangleCount
        return true
    }

    fun clear() {
        captured.clear()
        triangleCount = 0
    }

    fun sameGeometry(other: GpuPoseStream): Boolean =
        captured.size == other.captured.size && captured.indices.all { captured[it].sameGeometry(other.captured[it]) }

    fun discardTextures(indices: IntArray): Boolean {
        val previous = triangleCount
        captured.removeIf {
            val remove = it.material.usesAnyTexture(indices)
            if (remove) triangleCount -= it.triangleCount
            remove
        }
        return previous != triangleCount
    }

    private companion object {
        val shapes = WeakHashMap<ModelPart.Cube, GpuPoseShape>()
    }
}

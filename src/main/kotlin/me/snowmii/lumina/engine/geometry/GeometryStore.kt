package me.snowmii.lumina.engine.geometry

import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import org.joml.Vector3fc
import java.util.ArrayList
import java.util.HashMap
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.sqrt

const val CANONICAL_ATTRIBUTE_FLOATS = 15
const val CANONICAL_SHADING_FLOATS = 4

data class MeshId(val epoch: Long, val value: Int)

data class CanonicalMesh(
    val vertexOffset: Int,
    val attributeOffset: Int,
    val primitiveCount: Int,
    val flags: Int,
    val vertexCount: Int,
)

data class Placement(
    val meshId: MeshId,
    val localX: Float,
    val localY: Float,
    val localZ: Float,
    val shadingOffset: Int,
    val outputLayer: ChunkSectionLayer,
)

data class SectionGeometry(
    val placements: Array<Placement>,
    /** Four floats per source quad: light level followed by average RGB tint. */
    val shading: FloatArray,
    val revision: Int = 0,
)

data class CanonicalCapture(
    val geometry: SectionGeometry,
    val triangles: Set<String>,
    /** GeometryStore epoch observed when compiler capture began. */
    val epoch: Long = GeometryStore.epoch(),
    /** Monotonic token assigned when section compilation starts; rejects late old results. */
    val sourceRevision: Long = Long.MIN_VALUE,
) {
    companion object {
        val EMPTY = CanonicalCapture(SectionGeometry(emptyArray(), FloatArray(0)), emptySet(), Long.MIN_VALUE)
    }
}

data class CanonicalMeshSnapshot(val mesh: CanonicalMesh, val vertices: FloatArray, val attributes: FloatArray)

/** Epoch-scoped append-only source geometry. Reload creates a new epoch. */
object GeometryStore {
    private val identityIds = IdentityHashMap<BakedQuad, Int>()
    private val meshesByKey = HashMap<MeshKey, MeshId>()
    private val meshes = ArrayList<CanonicalMesh>()
    private var nextId = 0
    private var epoch = 0L
    private var vertices = FloatArray(0)
    private var attributes = FloatArray(0)

    @Synchronized
    fun epoch(): Long = epoch

    @Synchronized
    fun clear() {
        identityIds.clear()
        meshesByKey.clear()
        meshes.clear()
        vertices = FloatArray(0)
        attributes = FloatArray(0)
        nextId = 0
        epoch++
    }

    @Synchronized
    fun snapshot(id: MeshId): CanonicalMeshSnapshot {
        check(id.epoch == epoch) { "stale mesh $id from geometry epoch $epoch" }
        return snapshotCurrent(id)
    }

    @Synchronized
    fun snapshots(captureEpoch: Long, ids: Collection<MeshId>): Map<MeshId, CanonicalMeshSnapshot>? {
        if (captureEpoch != epoch) return null
        return ids.distinct().associateWith(::snapshotCurrent)
    }

    private fun snapshotCurrent(id: MeshId): CanonicalMeshSnapshot {
        val mesh = meshes[id.value]
        return CanonicalMeshSnapshot(
            mesh,
            vertices.copyOfRange(mesh.vertexOffset, mesh.vertexOffset + mesh.vertexCount * 3),
            attributes.copyOfRange(mesh.attributeOffset, mesh.attributeOffset + mesh.primitiveCount * CANONICAL_ATTRIBUTE_FLOATS),
        )
    }

    @Synchronized
    fun <T> withCurrentEpoch(captureEpoch: Long, block: () -> T): T? =
        if (captureEpoch == epoch) block() else null

    @Synchronized
    fun meshes(): List<CanonicalMesh> = meshes.toList()

    @Synchronized
    fun vertexData(): FloatArray = vertices.copyOf()

    @Synchronized
    fun attributeData(): FloatArray = attributes.copyOf()

    @Synchronized
    fun intern(quads: List<CapturedBakedQuad>): MeshId {
        require(quads.isNotEmpty())
        val first = quads.first().quad
        val outputLayer = quads.first().outputLayer
        check(quads.all { it.outputLayer == outputLayer })
        val ids = IntArray(quads.size) { identityIds.getOrPut(quads[it].quad) { identityIds.size } }
        val key = MeshKey(ids, outputLayer)
        meshesByKey[key]?.let { return it }
        val vertexOffset = vertices.size
        val attrOffset = attributes.size
        val primitiveCount = quads.size * 2
        val nextVertices = vertices.copyOf(vertexOffset + primitiveCount * 9)
        val nextAttributes = attributes.copyOf(attrOffset + primitiveCount * CANONICAL_ATTRIBUTE_FLOATS)
        var vertexCursor = vertexOffset
        var attributeCursor = attrOffset
        for (captured in quads) {
            val quad = captured.quad
            val p = Array(4) { quad.position(it) }
            val uv = FloatArray(8) { index ->
                val packed = quad.packedUV(index / 2)
                if (index and 1 == 0) UVPair.unpackU(packed) else UVPair.unpackV(packed)
            }
            val normal = quad.direction().getUnitVec3f()
            for ((a, b, c) in arrayOf(intArrayOf(0, 1, 2), intArrayOf(2, 3, 0))) {
                val base = vertexCursor
                nextVertices[base] = p[a].x()
                nextVertices[base + 1] = p[a].y()
                nextVertices[base + 2] = p[a].z()
                nextVertices[base + 3] = p[b].x()
                nextVertices[base + 4] = p[b].y()
                nextVertices[base + 5] = p[b].z()
                nextVertices[base + 6] = p[c].x()
                nextVertices[base + 7] = p[c].y()
                nextVertices[base + 8] = p[c].z()
                vertexCursor += 9
                val attr = attributeCursor
                nextAttributes[attr] = if (outputLayer == ChunkSectionLayer.TRANSLUCENT) 1f else 0f
                nextAttributes[attr + 1] = 0f
                for (corner in 0..2) {
                    val source = intArrayOf(a, b, c)[corner]
                    nextAttributes[attr + 2 + corner * 2] = uv[source * 2]
                    nextAttributes[attr + 3 + corner * 2] = uv[source * 2 + 1]
                }
                nextAttributes[attr + 8] = normal.x()
                nextAttributes[attr + 9] = normal.y()
                nextAttributes[attr + 10] = normal.z()
                val tangent = tangent(normal.x(), normal.y(), normal.z(), uv, a, b, c, p)
                nextAttributes[attr + 11] = tangent[0]
                nextAttributes[attr + 12] = tangent[1]
                nextAttributes[attr + 13] = tangent[2]
                nextAttributes[attr + 14] = tangent[3]
                attributeCursor += CANONICAL_ATTRIBUTE_FLOATS
            }
        }
        vertices = nextVertices
        attributes = nextAttributes
        val id = MeshId(epoch, nextId++)
        meshesByKey[key] = id
        meshes += CanonicalMesh(vertexOffset, attrOffset, primitiveCount, flags(first), primitiveCount * 3)
        return id
    }

    private fun flags(quad: BakedQuad): Int = quad.materialInfo().flags()

    private fun tangent(nx: Float, ny: Float, nz: Float, uv: FloatArray, a: Int, b: Int, c: Int, p: Array<Vector3fc>): FloatArray {
        val e1x = p[b].x() - p[a].x()
        val e1y = p[b].y() - p[a].y()
        val e1z = p[b].z() - p[a].z()
        val e2x = p[c].x() - p[a].x()
        val e2y = p[c].y() - p[a].y()
        val e2z = p[c].z() - p[a].z()
        val du1 = uv[b * 2] - uv[a * 2]
        val dv1 = uv[b * 2 + 1] - uv[a * 2 + 1]
        val du2 = uv[c * 2] - uv[a * 2]
        val dv2 = uv[c * 2 + 1] - uv[a * 2 + 1]
        val det = du1 * dv2 - du2 * dv1
        if (abs(det) < 1e-12f) return orphanTangent(nx, ny, nz)
        val r = 1f / det
        var tx = (e1x * dv2 - e2x * dv1) * r
        var ty = (e1y * dv2 - e2y * dv1) * r
        var tz = (e1z * dv2 - e2z * dv1) * r
        val dot = nx * tx + ny * ty + nz * tz
        tx -= nx * dot
        ty -= ny * dot
        tz -= nz * dot
        val len = sqrt(tx * tx + ty * ty + tz * tz)
        if (len < 1e-8f) return orphanTangent(nx, ny, nz)
        tx /= len
        ty /= len
        tz /= len
        val bx = (-e1x * du2 + e2x * du1) * r
        val by = (-e1y * du2 + e2y * du1) * r
        val bz = (-e1z * du2 + e2z * du1) * r
        val handed = if ((ny * tz - nz * ty) * bx + (nz * tx - nx * tz) * by + (nx * ty - ny * tx) * bz < 0f) -1f else 1f
        return floatArrayOf(tx, ty, tz, handed)
    }

    private fun orphanTangent(nx: Float, ny: Float, nz: Float): FloatArray =
        if (abs(ny) < .999f) floatArrayOf(nz, 0f, -nx, 1f) else floatArrayOf(0f, -nz, 0f, 1f)

    private data class MeshKey(val ids: IntArray, val layer: ChunkSectionLayer) {
        override fun equals(other: Any?): Boolean = other is MeshKey && layer == other.layer && ids.contentEquals(other.ids)
        override fun hashCode(): Int = 31 * layer.hashCode() + ids.contentHashCode()
    }
}

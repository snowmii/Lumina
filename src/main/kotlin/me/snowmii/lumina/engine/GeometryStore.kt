package me.snowmii.lumina.engine

import com.mojang.blaze3d.vertex.QuadInstance
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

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

data class EmissivePrimitive(val placementIndex: Int, val primitiveIndex: Int, val sourceArea: Float)

data class SectionGeometry(
    val placements: Array<Placement>,
    /** Four floats per source quad: light level followed by average RGB tint. */
    val shading: FloatArray,
    val emissives: Array<EmissivePrimitive> = emptyArray(),
    val revision: Int = 0,
)

internal data class CapturedBakedQuad(
    val x: Float,
    val y: Float,
    val z: Float,
    val quad: BakedQuad,
    val colors: IntArray,
    val outputLayer: ChunkSectionLayer,
)

data class CanonicalCapture(
    val geometry: SectionGeometry,
    val triangles: Set<String>,
    /** GeometryStore epoch observed when compiler capture began. */
    val epoch: Long = GeometryStore.epoch(),
    /** Monotonic token assigned when section compilation starts; rejects late old results. */
    val sourceRevision: Long = Long.MIN_VALUE,
) {
    companion object { val EMPTY = CanonicalCapture(SectionGeometry(emptyArray(), FloatArray(0)), emptySet(), Long.MIN_VALUE) }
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

    @Synchronized fun epoch(): Long = epoch
    @Synchronized fun clear() {
        identityIds.clear(); meshesByKey.clear(); meshes.clear()
        vertices = FloatArray(0); attributes = FloatArray(0)
        nextId = 0; epoch++
    }
    @Synchronized fun mesh(id: MeshId): CanonicalMesh {
        check(id.epoch == epoch) { "stale mesh $id from geometry epoch $epoch" }
        return meshes[id.value]
    }
    @Synchronized internal fun snapshot(id: MeshId): CanonicalMeshSnapshot {
        check(id.epoch == epoch) { "stale mesh $id from geometry epoch $epoch" }
        return snapshotCurrent(id)
    }
    @Synchronized internal fun snapshots(captureEpoch: Long, ids: Collection<MeshId>): Map<MeshId, CanonicalMeshSnapshot>? {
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
    @Synchronized internal fun <T> withCurrentEpoch(captureEpoch: Long, block: () -> T): T? =
        if (captureEpoch == epoch) block() else null
    @Synchronized fun meshes(): List<CanonicalMesh> = meshes.toList()
    @Synchronized fun vertexData(): FloatArray = vertices.copyOf()
    @Synchronized fun attributeData(): FloatArray = attributes.copyOf()

    @Synchronized internal fun intern(quads: List<CapturedBakedQuad>): MeshId {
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
                nextVertices[base] = p[a].x(); nextVertices[base + 1] = p[a].y(); nextVertices[base + 2] = p[a].z()
                nextVertices[base + 3] = p[b].x(); nextVertices[base + 4] = p[b].y(); nextVertices[base + 5] = p[b].z()
                nextVertices[base + 6] = p[c].x(); nextVertices[base + 7] = p[c].y(); nextVertices[base + 8] = p[c].z()
                vertexCursor += 9
                val attr = attributeCursor
                nextAttributes[attr] = if (outputLayer == ChunkSectionLayer.TRANSLUCENT) 1f else 0f
                nextAttributes[attr + 1] = 0f
                for (corner in 0..2) {
                    val source = intArrayOf(a, b, c)[corner]
                    nextAttributes[attr + 2 + corner * 2] = uv[source * 2]
                    nextAttributes[attr + 3 + corner * 2] = uv[source * 2 + 1]
                }
                nextAttributes[attr + 8] = normal.x(); nextAttributes[attr + 9] = normal.y(); nextAttributes[attr + 10] = normal.z()
                val tangent = tangent(normal.x(), normal.y(), normal.z(), uv, a, b, c, p)
                nextAttributes[attr + 11] = tangent[0]; nextAttributes[attr + 12] = tangent[1]
                nextAttributes[attr + 13] = tangent[2]; nextAttributes[attr + 14] = tangent[3]
                attributeCursor += CANONICAL_ATTRIBUTE_FLOATS
            }
        }
        vertices = nextVertices; attributes = nextAttributes
        val id = MeshId(epoch, nextId++)
        meshesByKey[key] = id
        meshes += CanonicalMesh(vertexOffset, attrOffset, primitiveCount, flags(first), primitiveCount * 3)
        return id
    }

    private fun flags(quad: BakedQuad): Int = quad.materialInfo().flags()
    private fun tangent(nx: Float, ny: Float, nz: Float, uv: FloatArray, a: Int, b: Int, c: Int, p: Array<org.joml.Vector3fc>): FloatArray {
        val e1x = p[b].x() - p[a].x(); val e1y = p[b].y() - p[a].y(); val e1z = p[b].z() - p[a].z()
        val e2x = p[c].x() - p[a].x(); val e2y = p[c].y() - p[a].y(); val e2z = p[c].z() - p[a].z()
        val du1 = uv[b * 2] - uv[a * 2]; val dv1 = uv[b * 2 + 1] - uv[a * 2 + 1]
        val du2 = uv[c * 2] - uv[a * 2]; val dv2 = uv[c * 2 + 1] - uv[a * 2 + 1]
        val det = du1 * dv2 - du2 * dv1
        if (kotlin.math.abs(det) < 1e-12f) return orphanTangent(nx, ny, nz)
        val r = 1f / det
        var tx = (e1x * dv2 - e2x * dv1) * r; var ty = (e1y * dv2 - e2y * dv1) * r; var tz = (e1z * dv2 - e2z * dv1) * r
        val dot = nx * tx + ny * ty + nz * tz
        tx -= nx * dot; ty -= ny * dot; tz -= nz * dot
        val len = sqrt(tx * tx + ty * ty + tz * tz)
        if (len < 1e-8f) return orphanTangent(nx, ny, nz)
        tx /= len; ty /= len; tz /= len
        val bx = (-e1x * du2 + e2x * du1) * r; val by = (-e1y * du2 + e2y * du1) * r; val bz = (-e1z * du2 + e2z * du1) * r
        val handed = if ((ny * tz - nz * ty) * bx + (nz * tx - nx * tz) * by + (nx * ty - ny * tx) * bz < 0f) -1f else 1f
        return floatArrayOf(tx, ty, tz, handed)
    }
    private fun orphanTangent(nx: Float, ny: Float, nz: Float): FloatArray =
        if (kotlin.math.abs(ny) < .999f) floatArrayOf(nz, 0f, -nx, 1f) else floatArrayOf(0f, -nz, 0f, 1f)

    private data class MeshKey(val ids: IntArray, val layer: ChunkSectionLayer) {
        override fun equals(other: Any?): Boolean = other is MeshKey && layer == other.layer && ids.contentEquals(other.ids)
        override fun hashCode(): Int = 31 * layer.hashCode() + ids.contentHashCode()
    }
}

const val CANONICAL_ATTRIBUTE_FLOATS = 15
const val CANONICAL_SHADING_FLOATS = 4

/** Compile-thread collector called by VertexConsumer's default baked-quad method. */
object GeometryCapture {
    private data class State(
        val epoch: Long,
        val sourceRevision: Long,
        val records: MutableList<CapturedBakedQuad>,
        val layers: IdentityHashMap<Any, ChunkSectionLayer>,
    )
    private val active = ThreadLocal<State?>()
    private val nextSourceRevision = AtomicLong()

    @JvmStatic fun begin() {
        active.set(State(GeometryStore.epoch(), nextSourceRevision.incrementAndGet(), ArrayList(), IdentityHashMap()))
    }
    @JvmStatic fun abort() { active.remove() }
    @JvmStatic fun associate(builder: Any, layer: ChunkSectionLayer) {
        active.get()?.layers?.put(builder, layer)
    }
    /** Captures source geometry and tint only; QuadInstance lightmap is frame-local and unused by RT emission. */
    @JvmStatic fun record(consumer: Any, x: Float, y: Float, z: Float, quad: BakedQuad, instance: QuadInstance) {
        val state = active.get() ?: return
        val outputLayer = state.layers[consumer] ?: quad.materialInfo().layer
        state.records += CapturedBakedQuad(
            x, y, z, quad,
            IntArray(4) { instance.getColor(it) }, outputLayer,
        )
    }
    @JvmStatic fun finish(): CanonicalCapture {
        val state = active.get() ?: return CanonicalCapture.EMPTY
        active.remove()
        val records = state.records
        if (records.isEmpty()) return CanonicalCapture(SectionGeometry(emptyArray(), FloatArray(0)), emptySet(), state.epoch, state.sourceRevision)
        return GeometryStore.withCurrentEpoch(state.epoch) {
        val areaByCell = FloatArray(SECTION_CELL_COUNT)
        for (record in records) {
            val uv = quadUvs(record.quad)
            val light = normalizedLightLevel(
                me.snowmii.lumina.material.PbrMaterialAtlases.emissionCandidateStrength(uv),
                record.quad.materialInfo().lightEmission.toFloat(),
            )
            if (light == 0f) continue
            val cell = Triangle.cellIndexFromQuad(recordVertices(record))
            areaByCell[cell] += triangleArea(record, 0, 1, 2) + triangleArea(record, 2, 3, 0)
        }
        val groups = LinkedHashMap<GroupKey, MutableList<CapturedBakedQuad>>()
        for (record in records) {
            val key = GroupKey(record.x.toBits(), record.y.toBits(), record.z.toBits(), record.outputLayer)
            groups.getOrPut(key) { ArrayList() } += record
        }
        val placements = ArrayList<Placement>(groups.size)
        val shading = ArrayList<Float>()
        val emissives = ArrayList<EmissivePrimitive>()
        val triangleKeys = HashSet<String>()
        for (group in groups.values) {
            val mesh = GeometryStore.intern(group)
            val shadingOffset = shading.size
            group.forEach { record ->
                val uv = quadUvs(record.quad)
                val pbr = me.snowmii.lumina.material.PbrMaterialAtlases.emissionCandidateStrength(uv)
                val light = normalizedLightLevel(pbr, record.quad.materialInfo().lightEmission.toFloat())
                val tint = FloatArray(3) { channel ->
                    (0 until 4).fold(0f) { total, vertex -> total + ((record.colors[vertex] ushr (16 - channel * 8)) and 0xFF) } / (4f * 255f)
                }
                shading += light; shading += tint[0]; shading += tint[1]; shading += tint[2]
                if (light != 0f) {
                    val primitive = (shading.size - shadingOffset) / CANONICAL_SHADING_FLOATS * 2 - 2
                    val cell = Triangle.cellIndexFromQuad(recordVertices(record))
                    emissives += EmissivePrimitive(placements.size, primitive, areaByCell[cell])
                    emissives += EmissivePrimitive(placements.size, primitive + 1, areaByCell[cell])
                }
                triangleKeys += triangleKey(record, 0, 1, 2, record.outputLayer)
                triangleKeys += triangleKey(record, 2, 3, 0, record.outputLayer)
            }
            placements += Placement(mesh, group.first().x, group.first().y, group.first().z, shadingOffset, group.first().outputLayer)
        }
        CanonicalCapture(
            SectionGeometry(placements.toTypedArray(), shading.toFloatArray(), emissives.toTypedArray()),
            triangleKeys, state.epoch, state.sourceRevision,
        )
        } ?: CanonicalCapture(SectionGeometry(emptyArray(), FloatArray(0)), emptySet(), state.epoch, state.sourceRevision)
    }
    private data class GroupKey(val xBits: Int, val yBits: Int, val zBits: Int, val layer: ChunkSectionLayer)
    private const val SECTION_CELL_COUNT = 16 * 16 * 16
    private fun quadUvs(quad: BakedQuad): FloatArray = FloatArray(8) { i ->
        val packed = quad.packedUV(i / 2)
        if (i and 1 == 0) UVPair.unpackU(packed) else UVPair.unpackV(packed)
    }
    private fun recordVertices(record: CapturedBakedQuad): FloatArray {
        val v = FloatArray(12)
        for (i in 0..3) {
            val p = record.quad.position(i)
            v[i * 3] = p.x() + record.x; v[i * 3 + 1] = p.y() + record.y; v[i * 3 + 2] = p.z() + record.z
        }
        return v
    }
    private fun triangleArea(record: CapturedBakedQuad, a: Int, b: Int, c: Int): Float = triangleArea(recordVertices(record), a, b, c)
    private fun triangleArea(vertices: FloatArray, a: Int, b: Int, c: Int): Float {
        val abx = vertices[b * 3] - vertices[a * 3]; val aby = vertices[b * 3 + 1] - vertices[a * 3 + 1]; val abz = vertices[b * 3 + 2] - vertices[a * 3 + 2]
        val acx = vertices[c * 3] - vertices[a * 3]; val acy = vertices[c * 3 + 1] - vertices[a * 3 + 1]; val acz = vertices[c * 3 + 2] - vertices[a * 3 + 2]
        val cx = aby * acz - abz * acy; val cy = abz * acx - abx * acz; val cz = abx * acy - aby * acx
        return 0.5f * sqrt(cx * cx + cy * cy + cz * cz)
    }
    internal fun triangleKey(vertices: FloatArray, a: Int, b: Int, c: Int): String = triangleKey(vertices, null, a, b, c, null)
    internal fun triangleKey(vertices: FloatArray, a: Int, b: Int, c: Int, layer: ChunkSectionLayer): String =
        triangleKey(vertices, null, a, b, c, layer)
    internal fun triangleKey(vertices: FloatArray, uvs: FloatArray?, a: Int, b: Int, c: Int, layer: ChunkSectionLayer?): String {
        val corners = listOf(a, b, c).sortedWith(compareBy({ vertices[it * 3] }, { vertices[it * 3 + 1] }, { vertices[it * 3 + 2] }))
        val prefix = layer?.name?.plus(":") ?: ""
        return prefix + corners.joinToString(";") { i ->
            val uv = if (uvs == null) "" else ",${uvs[i * 2].toBits()},${uvs[i * 2 + 1].toBits()}"
            "${vertices[i * 3].toBits()},${vertices[i * 3 + 1].toBits()},${vertices[i * 3 + 2].toBits()}$uv"
        }
    }
    private fun triangleKey(record: CapturedBakedQuad, a: Int, b: Int, c: Int, layer: ChunkSectionLayer): String =
        triangleKey(recordVertices(record), quadUvs(record.quad), a, b, c, layer)
}
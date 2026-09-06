package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.QuadInstance
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

data class CapturedBakedQuad(
    val x: Float,
    val y: Float,
    val z: Float,
    val quad: BakedQuad,
    val colors: IntArray,
    val outputLayer: ChunkSectionLayer,
)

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

    @JvmStatic
    fun begin(): Long {
        val revision = nextSourceRevision.incrementAndGet()
        active.set(State(GeometryStore.epoch(), revision, ArrayList(), IdentityHashMap()))
        return revision
    }

    @JvmStatic
    fun associate(builder: Any, layer: ChunkSectionLayer) {
        active.get()?.layers?.put(builder, layer)
    }

    /** Captures source geometry and tint only; QuadInstance lightmap is frame-local and unused by RT emission. */
    @JvmStatic
    fun record(consumer: Any, x: Float, y: Float, z: Float, quad: BakedQuad, instance: QuadInstance) {
        val state = active.get() ?: return
        val outputLayer = state.layers[consumer] ?: quad.materialInfo().layer
        state.records += CapturedBakedQuad(
            x,
            y,
            z,
            quad,
            IntArray(4) { instance.getColor(it) },
            outputLayer,
        )
    }

    @JvmStatic
    fun finish(): CanonicalCapture {
        val state = active.get() ?: return CanonicalCapture.EMPTY
        active.remove()
        val records = state.records
        if (records.isEmpty()) {
            return CanonicalCapture(
                SectionGeometry(emptyArray(), FloatArray(0)),
                emptySet(),
                state.epoch,
                state.sourceRevision,
            )
        }
        return GeometryStore.withCurrentEpoch(state.epoch) {
            val groups = LinkedHashMap<GroupKey, MutableList<CapturedBakedQuad>>()
            for (record in records) {
                val key = GroupKey(record.x.toBits(), record.y.toBits(), record.z.toBits(), record.outputLayer)
                groups.getOrPut(key) { ArrayList() } += record
            }
            val placements = ArrayList<Placement>(groups.size)
            val shading = ArrayList<Float>()
            val triangleKeys = HashSet<String>()
            for (group in groups.values) {
                val mesh = GeometryStore.intern(group)
                val shadingOffset = shading.size
                group.forEach { record ->
                    val uv = quadUvs(record.quad)
                    val pbr = PbrMaterialAtlases.emissionCandidateStrength(uv)
                    val light = normalizedLightLevel(pbr, record.quad.materialInfo().lightEmission.toFloat())
                    val tint = FloatArray(3) { channel ->
                        (0..<4).fold(0f) { total, vertex ->
                            total + ((record.colors[vertex] ushr (16 - channel * 8)) and 0xFF)
                        } / (4f * 255f)
                    }
                    shading += light
                    shading += tint[0]
                    shading += tint[1]
                    shading += tint[2]
                    triangleKeys += triangleKey(record, 0, 1, 2, record.outputLayer)
                    triangleKeys += triangleKey(record, 2, 3, 0, record.outputLayer)
                }
                placements += Placement(
                    mesh,
                    group.first().x,
                    group.first().y,
                    group.first().z,
                    shadingOffset,
                    group.first().outputLayer,
                )
            }
            CanonicalCapture(
                SectionGeometry(placements.toTypedArray(), shading.toFloatArray()),
                triangleKeys,
                state.epoch,
                state.sourceRevision,
            )
        } ?: CanonicalCapture(
            SectionGeometry(emptyArray(), FloatArray(0)),
            emptySet(),
            state.epoch,
            state.sourceRevision,
        )
    }

    private data class GroupKey(val xBits: Int, val yBits: Int, val zBits: Int, val layer: ChunkSectionLayer)

    fun quadUvs(quad: BakedQuad): FloatArray = FloatArray(8) { i ->
        val packed = quad.packedUV(i / 2)
        if (i and 1 == 0) UVPair.unpackU(packed) else UVPair.unpackV(packed)
    }

    private fun recordVertices(record: CapturedBakedQuad): FloatArray {
        val v = FloatArray(12)
        for (i in 0..3) {
            val p = record.quad.position(i)
            v[i * 3] = p.x() + record.x
            v[i * 3 + 1] = p.y() + record.y
            v[i * 3 + 2] = p.z() + record.z
        }
        return v
    }

    fun triangleKey(vertices: FloatArray, a: Int, b: Int, c: Int, layer: ChunkSectionLayer): String =
        triangleKey(vertices, null, a, b, c, layer)

    fun triangleKey(vertices: FloatArray, uvs: FloatArray?, a: Int, b: Int, c: Int, layer: ChunkSectionLayer?): String {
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

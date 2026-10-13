package me.snowmii.lumina.engine.geometry

import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import java.util.concurrent.atomic.AtomicLong

/** Compile-thread collector called by SectionCompiler to track revision and epoch lifetime metadata. */
object GeometryCapture {
    private data class State(val epoch: Long, val sourceRevision: Long)

    private val active = ThreadLocal<State?>()
    private val nextSourceRevision = AtomicLong()

    @JvmStatic
    fun reserveRevision(): Long = nextSourceRevision.incrementAndGet()

    /** Completed section meshes already contain every quad; retain only lifetime metadata. */
    @JvmStatic
    fun beginMeshCapture(): Long {
        val revision = reserveRevision()
        active.set(State(GeometryStore.epoch(), revision))
        return revision
    }

    @JvmStatic
    fun finish(): CanonicalCapture {
        val state = active.get() ?: return CanonicalCapture.EMPTY
        active.remove()
        return CanonicalCapture(
            SectionGeometry.EMPTY,
            emptySet(),
            state.epoch,
            state.sourceRevision,
        )
    }

    fun triangleKey(vertices: FloatArray, a: Int, b: Int, c: Int, layer: ChunkSectionLayer): TriangleKey =
        triangleKey(vertices, null, a, b, c, layer)

    fun triangleKey(vertices: FloatArray, uvs: FloatArray?, a: Int, b: Int, c: Int, layer: ChunkSectionLayer?): TriangleKey {
        fun compare(left: Int, right: Int): Int {
            for (axis in 0..2) {
                val order = vertices[left * 3 + axis].compareTo(vertices[right * 3 + axis])
                if (order != 0) return order
            }
            return 0
        }
        var first = a
        var second = b
        var third = c
        if (compare(first, second) > 0) { val swap = first; first = second; second = swap }
        if (compare(second, third) > 0) { val swap = second; second = third; third = swap }
        if (compare(first, second) > 0) { val swap = first; first = second; second = swap }
        val stride = if (uvs == null) 3 else 5
        val bits = IntArray(stride * 3)
        for (corner in 0..2) {
            val vertex = when (corner) { 0 -> first; 1 -> second; else -> third }
            for (axis in 0..2) bits[corner * stride + axis] = vertices[vertex * 3 + axis].toBits()
            if (uvs != null) {
                bits[corner * stride + 3] = uvs[vertex * 2].toBits()
                bits[corner * stride + 4] = uvs[vertex * 2 + 1].toBits()
            }
        }
        return TriangleKey(layer, bits)
    }
}

/** Exact position/UV identity, independent of winding; hash collisions still compare every bit. */
class TriangleKey internal constructor(private val layer: ChunkSectionLayer?, private val bits: IntArray) {
    override fun equals(other: Any?): Boolean = other is TriangleKey && layer == other.layer && bits.contentEquals(other.bits)
    override fun hashCode(): Int = 31 * (layer?.hashCode() ?: 0) + bits.contentHashCode()
}

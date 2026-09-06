package me.snowmii.lumina.engine.geometry

/**
 * Compact CPU storage for HW section geometry — avoids per-triangle object graphs
 * (Triangle/Vertex/Vector3f) that were blowing host RAM across render distance.
 *
 * Layout per tri in [posUvLight]: 9×pos + 6×uv + normalized light + RGB tint (19 floats).
 * [meta]: cellIndex in low 12 bits, opaque flag in bit 12.
 */
class PackedTriangles(
    val count: Int,
    val posUvLight: FloatArray,
    val meta: IntArray,
) {
    fun isEmpty(): Boolean = count == 0

    companion object {
        const val FLOATS_PER_TRI = 19
        const val META_OPAQUE = 1 shl 12
        const val META_TRANSLUCENT = 1 shl 13
        val EMPTY = PackedTriangles(0, FloatArray(0), IntArray(0))

        fun opaque(meta: Int): Boolean = meta and META_OPAQUE != 0
        fun translucent(meta: Int): Boolean = meta and META_TRANSLUCENT != 0
        fun cellIndex(meta: Int): Int = meta and 0xFFF
    }
}

/** Single-pass mesh capture without ArrayList → array copies. */
class PackedTrianglesBuilder(initialTris: Int = 512) {
    private var posCap = initialTris * PackedTriangles.FLOATS_PER_TRI
    private var metaCap = initialTris
    private var posUvLight = FloatArray(posCap)
    private var meta = IntArray(metaCap)
    private val trianglePositions = HashSet<TrianglePositionKey>(initialTris)
    var count = 0
        private set

    fun appendTri(
        vertices: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
        a: Int,
        b: Int,
        c: Int,
        opaque: Boolean,
        translucent: Boolean,
        emissionLevel: Float,
        cellIndex: Int,
    ) {
        if (!trianglePositions.add(TrianglePositionKey.of(vertices, a, b, c))) return
        ensure(count + 1)
        val base = count * PackedTriangles.FLOATS_PER_TRI
        posUvLight[base] = vertices[a * 3]
        posUvLight[base + 1] = vertices[a * 3 + 1]
        posUvLight[base + 2] = vertices[a * 3 + 2]
        posUvLight[base + 3] = vertices[b * 3]
        posUvLight[base + 4] = vertices[b * 3 + 1]
        posUvLight[base + 5] = vertices[b * 3 + 2]
        posUvLight[base + 6] = vertices[c * 3]
        posUvLight[base + 7] = vertices[c * 3 + 1]
        posUvLight[base + 8] = vertices[c * 3 + 2]
        posUvLight[base + 9] = uvs[a * 2]
        posUvLight[base + 10] = uvs[a * 2 + 1]
        posUvLight[base + 11] = uvs[b * 2]
        posUvLight[base + 12] = uvs[b * 2 + 1]
        posUvLight[base + 13] = uvs[c * 2]
        posUvLight[base + 14] = uvs[c * 2 + 1]
        posUvLight[base + 15] = emissionLevel
        for (channel in 0..<3) {
            posUvLight[base + 16 + channel] =
                (colors[a * 3 + channel] + colors[b * 3 + channel] + colors[c * 3 + channel]) / 3f
        }
        meta[count] = cellIndex or
            (if (opaque) PackedTriangles.META_OPAQUE else 0) or
            (if (translucent) PackedTriangles.META_TRANSLUCENT else 0)
        count++
    }

    fun buildHw(): PackedTriangles {
        if (count == 0) return PackedTriangles.EMPTY
        return PackedTriangles(
            count,
            posUvLight.copyOf(count * PackedTriangles.FLOATS_PER_TRI),
            meta.copyOf(count),
        )
    }

    private fun ensure(needed: Int) {
        if (needed <= metaCap) return
        val cap = maxOf(needed * 2, metaCap * 2, 64)
        posUvLight = posUvLight.copyOf(cap * PackedTriangles.FLOATS_PER_TRI)
        meta = meta.copyOf(cap)
        metaCap = cap
    }

    private class TrianglePositionKey private constructor(private val bits: IntArray) {
        override fun equals(other: Any?): Boolean =
            other is TrianglePositionKey && bits.contentEquals(other.bits)

        override fun hashCode(): Int = bits.contentHashCode()

        companion object {
            fun of(vertices: FloatArray, a: Int, b: Int, c: Int): TrianglePositionKey {
                val corners = arrayOf(a, b, c).sortedWith { left, right ->
                    compareCorner(vertices, left, right)
                }
                return TrianglePositionKey(IntArray(9) { index ->
                    val value = vertices[corners[index / 3] * 3 + index % 3]
                    if (value == 0f) 0 else value.toBits()
                })
            }

            private fun compareCorner(vertices: FloatArray, left: Int, right: Int): Int {
                for (axis in 0..2) {
                    val comparison = vertices[left * 3 + axis].compareTo(vertices[right * 3 + axis])
                    if (comparison != 0) return comparison
                }
                return 0
            }
        }
    }
}

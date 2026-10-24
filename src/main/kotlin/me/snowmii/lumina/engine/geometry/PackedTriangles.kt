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
        const val META_CUTOUT = 1 shl 14
        /** Fallback tri from greedy merge — shader retile UV via world-space fract. */
        val EMPTY = PackedTriangles(0, FloatArray(0), IntArray(0))

        fun opaque(meta: Int): Boolean = meta and META_OPAQUE != 0
        fun translucent(meta: Int): Boolean = meta and META_TRANSLUCENT != 0
        fun cutout(meta: Int): Boolean = meta and META_CUTOUT != 0
        fun cellIndex(meta: Int): Int = meta and 0xFFF
    }
}

/** Single-pass mesh capture without ArrayList → array copies. */
class PackedTrianglesBuilder(initialTris: Int = 512) {
    private var posCap = initialTris * PackedTriangles.FLOATS_PER_TRI
    private var metaCap = initialTris
    private var posUvLight = FloatArray(posCap)
    private var meta = IntArray(metaCap)
    private val trianglePositions = TrianglePositions(initialTris)
    var count = 0
        private set
    internal val retainedBytes: Int get() = (posUvLight.size + meta.size) * Float.SIZE_BYTES + trianglePositions.retainedBytes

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
        cutout: Boolean = false,
    ) {
        if (!trianglePositions.add(vertices, a, b, c)) return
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
            (if (translucent) PackedTriangles.META_TRANSLUCENT else 0) or
            (if (cutout) PackedTriangles.META_CUTOUT else 0)
        count++
    }

    /** Replace each emissive triangle's placeholder level with its cell's resolved level. */
    fun resolveEmission(level: (cell: Int) -> Float) {
        for (i in 0..<count) {
            val index = i * PackedTriangles.FLOATS_PER_TRI + 15
            if (posUvLight[index] != 0f) posUvLight[index] = level(PackedTriangles.cellIndex(meta[i]))
        }
    }

    fun clear() {
        count = 0
        trianglePositions.clear()
    }

    fun buildHw(): PackedTriangles {
        if (count == 0) return PackedTriangles.EMPTY
        return PackedTriangles(
            count,
            posUvLight.copyOf(count * PackedTriangles.FLOATS_PER_TRI),
            meta.copyOf(count),
        )
    }

    /** Compare the live prefix without allocating immutable copies for an unchanged frame. */
    internal fun matches(triangles: PackedTriangles, positionTolerance: Float): Boolean {
        if (count != triangles.count) return false
        for (index in 0..<count) if (meta[index] != triangles.meta[index]) return false
        for (index in 0..<count * PackedTriangles.FLOATS_PER_TRI) {
            val first = posUvLight[index]
            val second = triangles.posUvLight[index]
            if (index % PackedTriangles.FLOATS_PER_TRI < 9) {
                if (!first.isFinite() || !second.isFinite() || kotlin.math.abs(first - second) > positionTolerance) return false
            } else if (first != second) return false
        }
        return true
    }

    private fun ensure(needed: Int) {
        if (needed <= metaCap) return
        val cap = maxOf(needed * 2, metaCap * 2, 64)
        posUvLight = posUvLight.copyOf(cap * PackedTriangles.FLOATS_PER_TRI)
        meta = meta.copyOf(cap)
        metaCap = cap
    }

    /** Exact position deduplication without a key object and HashMap node per triangle. */
    private class TrianglePositions(initialSize: Int) {
        private var keys = IntArray(maxOf(initialSize, 1) * 9)
        private var slots = IntArray(it.unimi.dsi.fastutil.HashCommon.arraySize(maxOf(initialSize, 1), 0.65f))
        private val scratch = IntArray(9)
        private var size = 0
        val retainedBytes: Int get() = (keys.size + slots.size + scratch.size) * Int.SIZE_BYTES

        fun clear() {
            slots.fill(0)
            size = 0
        }

        fun add(vertices: FloatArray, a: Int, b: Int, c: Int): Boolean {
            var first = a
            var second = b
            var third = c
            if (compareCorner(vertices, first, second) > 0) { val swap = first; first = second; second = swap }
            if (compareCorner(vertices, second, third) > 0) {
                val swap = second; second = third; third = swap
                if (compareCorner(vertices, first, second) > 0) { val next = first; first = second; second = next }
            }
            for (axis in 0..2) {
                scratch[axis] = coordBits(vertices[first * 3 + axis])
                scratch[3 + axis] = coordBits(vertices[second * 3 + axis])
                scratch[6 + axis] = coordBits(vertices[third * 3 + axis])
            }
            var slot = hash(scratch, 0) and (slots.size - 1)
            while (slots[slot] != 0) {
                val offset = (slots[slot] - 1) * 9
                var equal = true
                for (index in 0..<9) if (keys[offset + index] != scratch[index]) { equal = false; break }
                if (equal) return false
                slot = (slot + 1) and (slots.size - 1)
            }
            if ((size + 1) * 10 >= slots.size * 6) {
                growSlots()
                slot = hash(scratch, 0) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
            }
            if ((size + 1) * 9 > keys.size) keys = keys.copyOf(maxOf((size + 1) * 9, keys.size * 2))
            scratch.copyInto(keys, size * 9)
            slots[slot] = ++size
            return true
        }

        private fun growSlots() {
            slots = IntArray(slots.size * 2)
            for (index in 0..<size) {
                var slot = hash(keys, index * 9) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
                slots[slot] = index + 1
            }
        }

        private fun hash(values: IntArray, offset: Int): Int {
            var hash = 0
            for (index in 0..<9) hash = Integer.rotateLeft(hash xor values[offset + index], 13) * -1640531527
            return it.unimi.dsi.fastutil.HashCommon.mix(hash)
        }

        private fun coordBits(value: Float): Int = if (value == 0f) 0 else value.toBits()

        private fun compareCorner(vertices: FloatArray, left: Int, right: Int): Int {
            for (axis in 0..2) {
                val comparison = vertices[left * 3 + axis].compareTo(vertices[right * 3 + axis])
                if (comparison != 0) return comparison
            }
            return 0
        }
    }
}

package me.snowmii.lumina.engine.geometry

import java.util.BitSet

class PackedTriangles(
    val count: Int,
    val posUvLight: FloatArray,
    val meta: IntArray,
    val rainCorners: ShortArray = ShortArray(0),
    private val pairedStarts: BitSet = BitSet(0),
) {
    fun isEmpty(): Boolean = count == 0
    fun rainReach(index: Int): Int = if (index < rainCorners.size) rainCorners[index].toInt() and 0xFFFF else 0
    internal fun startsPair(index: Int): Boolean = pairedStarts[index]

    companion object {
        const val FLOATS_PER_TRI = 19
        const val META_OPAQUE = 1 shl 12
        const val META_TRANSLUCENT = 1 shl 13
        const val META_CUTOUT = 1 shl 14
        const val META_THIN = 1 shl 15
        private const val META_FACE_FLAGS_SHIFT = 16
        val EMPTY = PackedTriangles(0, FloatArray(0), IntArray(0))

        fun opaque(meta: Int): Boolean = meta and META_OPAQUE != 0
        fun translucent(meta: Int): Boolean = meta and META_TRANSLUCENT != 0
        fun cutout(meta: Int): Boolean = meta and META_CUTOUT != 0
        fun thin(meta: Int): Boolean = meta and META_THIN != 0
        fun cellIndex(meta: Int): Int = meta and 0xFFF
        fun faceFlags(meta: Int): Int = meta ushr META_FACE_FLAGS_SHIFT
        fun metaFaceFlags(faceFlags: Int): Int = (faceFlags and 0xFFFF) shl META_FACE_FLAGS_SHIFT
        const val CORNER_REACH_BITS = 4
    }
}

class PackedTrianglesBuilder(initialTris: Int = 512) {
    private val pairedStarts = BitSet(initialTris)
    private var posCap = initialTris * PackedTriangles.FLOATS_PER_TRI
    private var metaCap = initialTris
    private var posUvLight = FloatArray(posCap)
    private var meta = IntArray(metaCap)
    private var rainCorners = ShortArray(metaCap)
    private val keyScratch = IntArray(15)
    private val trianglePositions = IntTupleSet(15, initialTris)
    private val solidPositions = IntTupleSet(9, initialTris)
    private val overlayNormal = FloatArray(3)
    var count = 0
        private set
    internal val retainedBytes: Int get() = (posUvLight.size + meta.size) * Float.SIZE_BYTES +
        rainCorners.size * Short.SIZE_BYTES + pairedStarts.size() / Byte.SIZE_BITS +
        keyScratch.size * Int.SIZE_BYTES + trianglePositions.retainedBytes + solidPositions.retainedBytes

    fun appendQuad(
        vertices: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
        opaque: Boolean,
        translucent: Boolean,
        emissionLevel: Float,
        cellIndex: Int,
        cutout: Boolean,
        thin: Boolean,
        faceFlags: Int,
        cornerRainReach: Int,
    ) {
        val first = count
        appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, emissionLevel, cellIndex,
            cutout, thin, faceFlags, cornerRainReach)
        appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, emissionLevel, cellIndex,
            cutout, thin, faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI, cornerRainReach)
        if (count == first + 2) pairedStarts.set(first)
    }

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
        thin: Boolean = false,
        faceFlags: Int = 0,
        cornerRainReach: Int = 0,
        deduplicate: Boolean = true,
    ) {
        if (deduplicate || opaque) fillSortedTriangleKey(vertices, uvs, a, b, c)
        if (deduplicate && !trianglePositions.add(keyScratch)) return
        if (opaque) solidPositions.add(keyScratch)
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
            (if (cutout) PackedTriangles.META_CUTOUT else 0) or
            (if (thin) PackedTriangles.META_THIN else 0) or
            PackedTriangles.metaFaceFlags(faceFlags)
        rainCorners[count] = cornerRainReach.toShort()
        count++
    }

    fun resolveEmission(level: (cell: Int) -> Float) {
        for (i in 0..<count) {
            val index = i * PackedTriangles.FLOATS_PER_TRI + 15
            if (posUvLight[index] != 0f) posUvLight[index] = level(PackedTriangles.cellIndex(meta[i]))
        }
    }

    fun offsetCoplanarOverlays(offset: Float = OVERLAY_NORMAL_OFFSET) {
        if (solidPositions.isEmpty()) return
        val normal = overlayNormal
        for (i in 0..<count) {
            if (!PackedTriangles.cutout(meta[i])) continue
            val base = i * PackedTriangles.FLOATS_PER_TRI
            fillSortedPositionKey(posUvLight, base, base + 3, base + 6)
            if (!solidPositions.contains(keyScratch)) continue
            TriangleRecord.geometricNormal(
                posUvLight[base], posUvLight[base + 1], posUvLight[base + 2],
                posUvLight[base + 3], posUvLight[base + 4], posUvLight[base + 5],
                posUvLight[base + 6], posUvLight[base + 7], posUvLight[base + 8],
                normal,
            )
            val dx = normal[0] * offset
            val dy = normal[1] * offset
            val dz = normal[2] * offset
            for (v in 0..<3) {
                posUvLight[base + v * 3] += dx
                posUvLight[base + v * 3 + 1] += dy
                posUvLight[base + v * 3 + 2] += dz
            }
        }
    }

    fun clear() {
        count = 0
        pairedStarts.clear()
        trianglePositions.clear()
        solidPositions.clear()
    }

    fun buildHw(): PackedTriangles {
        if (count == 0) return PackedTriangles.EMPTY
        return PackedTriangles(
            count,
            posUvLight.copyOf(count * PackedTriangles.FLOATS_PER_TRI),
            meta.copyOf(count),
            rainCorners.copyOf(count),
            pairedStarts.clone() as BitSet,
        )
    }

    internal fun borrowHw(): PackedTriangles =
        if (count == 0) PackedTriangles.EMPTY else PackedTriangles(count, posUvLight, meta, rainCorners, pairedStarts)

    private fun ensure(needed: Int) {
        if (needed <= metaCap) return
        val cap = maxOf(needed * 2, metaCap * 2, 64)
        posUvLight = posUvLight.copyOf(cap * PackedTriangles.FLOATS_PER_TRI)
        meta = meta.copyOf(cap)
        rainCorners = rainCorners.copyOf(cap)
        metaCap = cap
    }

    private fun fillSortedTriangleKey(vertices: FloatArray, uvs: FloatArray, a: Int, b: Int, c: Int) {
        var first = a
        var second = b
        var third = c
        if (compareOffset(vertices, first * 3, second * 3) > 0) { val swap = first; first = second; second = swap }
        if (compareOffset(vertices, second * 3, third * 3) > 0) {
            val swap = second; second = third; third = swap
            if (compareOffset(vertices, first * 3, second * 3) > 0) { val next = first; first = second; second = next }
        }
        for (axis in 0..2) {
            keyScratch[axis] = coordBits(vertices[first * 3 + axis])
            keyScratch[3 + axis] = coordBits(vertices[second * 3 + axis])
            keyScratch[6 + axis] = coordBits(vertices[third * 3 + axis])
        }
        for (axis in 0..1) {
            keyScratch[9 + axis] = coordBits(uvs[first * 2 + axis])
            keyScratch[11 + axis] = coordBits(uvs[second * 2 + axis])
            keyScratch[13 + axis] = coordBits(uvs[third * 2 + axis])
        }
    }

    private fun fillSortedPositionKey(values: FloatArray, a: Int, b: Int, c: Int) {
        var first = a
        var second = b
        var third = c
        if (compareOffset(values, first, second) > 0) { val swap = first; first = second; second = swap }
        if (compareOffset(values, second, third) > 0) {
            val swap = second; second = third; third = swap
            if (compareOffset(values, first, second) > 0) { val next = first; first = second; second = next }
        }
        for (axis in 0..2) {
            keyScratch[axis] = coordBits(values[first + axis])
            keyScratch[3 + axis] = coordBits(values[second + axis])
            keyScratch[6 + axis] = coordBits(values[third + axis])
        }
    }

    private fun coordBits(value: Float): Int = if (value == 0f) 0 else value.toBits()

    private fun compareOffset(values: FloatArray, left: Int, right: Int): Int {
        for (axis in 0..2) {
            val comparison = values[left + axis].compareTo(values[right + axis])
            if (comparison != 0) return comparison
        }
        return 0
    }

    private class IntTupleSet(private val arity: Int, initialSize: Int) {
        private var keys = IntArray(maxOf(initialSize, 1) * arity)
        private var slots = IntArray(it.unimi.dsi.fastutil.HashCommon.arraySize(maxOf(initialSize, 1), 0.65f))
        private var size = 0
        val retainedBytes: Int get() = (keys.size + slots.size) * Int.SIZE_BYTES
        fun isEmpty(): Boolean = size == 0

        fun clear() {
            slots.fill(0)
            size = 0
        }

        fun add(tuple: IntArray): Boolean {
            var slot = hash(tuple, 0) and (slots.size - 1)
            while (slots[slot] != 0) {
                if (matches((slots[slot] - 1) * arity, tuple)) return false
                slot = (slot + 1) and (slots.size - 1)
            }
            if ((size + 1) * 10 >= slots.size * 6) {
                growSlots()
                slot = hash(tuple, 0) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
            }
            val offset = size * arity
            if (offset == keys.size) keys = keys.copyOf(keys.size * 2)
            tuple.copyInto(keys, offset, endIndex = arity)
            slots[slot] = ++size
            return true
        }

        fun contains(tuple: IntArray): Boolean {
            if (size == 0) return false
            var slot = hash(tuple, 0) and (slots.size - 1)
            while (slots[slot] != 0) {
                if (matches((slots[slot] - 1) * arity, tuple)) return true
                slot = (slot + 1) and (slots.size - 1)
            }
            return false
        }

        private fun matches(offset: Int, tuple: IntArray): Boolean {
            for (index in 0..<arity) if (keys[offset + index] != tuple[index]) return false
            return true
        }

        private fun growSlots() {
            slots = IntArray(slots.size * 2)
            for (index in 0..<size) {
                var slot = hash(keys, index * arity) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
                slots[slot] = index + 1
            }
        }

        private fun hash(values: IntArray, offset: Int): Int {
            var hash = 0
            for (index in 0..<arity) hash = Integer.rotateLeft(hash xor values[offset + index], 13) * -1640531527
            return it.unimi.dsi.fastutil.HashCommon.mix(hash)
        }
    }

    companion object {
        const val OVERLAY_NORMAL_OFFSET = 2e-4f
    }
}

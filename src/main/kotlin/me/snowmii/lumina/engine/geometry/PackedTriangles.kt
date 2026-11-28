package me.snowmii.lumina.engine.geometry

import java.util.Arrays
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

    internal fun contentHash(): Int {
        var hash = posUvLight.contentHashCode()
        hash = 31 * hash + meta.contentHashCode()
        hash = 31 * hash + rainCorners.contentHashCode()
        return 31 * hash + pairedStarts.hashCode()
    }

    internal fun contentEquals(other: PackedTriangles): Boolean =
        count == other.count && posUvLight.contentEquals(other.posUvLight) && meta.contentEquals(other.meta) &&
            rainCorners.contentEquals(other.rainCorners) && pairedStarts == other.pairedStarts

    internal fun contentEquals(count: Int, positions: FloatArray, metadata: IntArray, rain: ShortArray, pairs: BitSet): Boolean =
        this.count == count && Arrays.equals(posUvLight, 0, posUvLight.size, positions, 0, count * FLOATS_PER_TRI) &&
            Arrays.equals(meta, 0, meta.size, metadata, 0, count) &&
            Arrays.equals(rainCorners, 0, rainCorners.size, rain, 0, count) && pairedStarts == pairs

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
    private val trianglePositions = TrianglePositions(initialTris)
    private val solidPositions = SolidTrianglePositions(initialTris)
    private val overlayNormal = FloatArray(3)
    var count = 0
        private set
    internal val retainedBytes: Int get() = (posUvLight.size + meta.size) * Float.SIZE_BYTES +
        rainCorners.size * Short.SIZE_BYTES + pairedStarts.size() / Byte.SIZE_BITS +
        trianglePositions.retainedBytes + solidPositions.retainedBytes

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
        if (deduplicate && !trianglePositions.add(vertices, uvs, a, b, c)) return
        if (opaque) solidPositions.add(vertices, a, b, c)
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
            if (!solidPositions.contains(posUvLight, base)) continue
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

    internal fun contentEquals(triangles: PackedTriangles): Boolean =
        triangles.contentEquals(count, posUvLight, meta, rainCorners, pairedStarts)

    internal fun matches(triangles: PackedTriangles, positionTolerance: Float): Boolean {
        if (count != triangles.count) return false
        for (index in 0..<count) {
            if (meta[index] != triangles.meta[index]) return false
            if ((rainCorners[index].toInt() and 0xFFFF) != triangles.rainReach(index)) return false
        }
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
        rainCorners = rainCorners.copyOf(cap)
        metaCap = cap
    }

    private class TrianglePositions(initialSize: Int) {
        private val scratch = IntArray(15)
        private var keys = IntArray(maxOf(initialSize, 1) * scratch.size)
        private var slots = IntArray(it.unimi.dsi.fastutil.HashCommon.arraySize(maxOf(initialSize, 1), 0.65f))
        private var size = 0
        val retainedBytes: Int get() = (keys.size + slots.size + scratch.size) * Int.SIZE_BYTES

        fun clear() {
            slots.fill(0)
            size = 0
        }

        fun add(vertices: FloatArray, uvs: FloatArray, a: Int, b: Int, c: Int): Boolean {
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
            for (axis in 0..1) {
                scratch[9 + axis] = coordBits(uvs[first * 2 + axis])
                scratch[11 + axis] = coordBits(uvs[second * 2 + axis])
                scratch[13 + axis] = coordBits(uvs[third * 2 + axis])
            }
            var slot = hash(scratch, 0) and (slots.size - 1)
            while (slots[slot] != 0) {
                val offset = (slots[slot] - 1) * scratch.size
                var equal = true
                for (index in scratch.indices) if (keys[offset + index] != scratch[index]) { equal = false; break }
                if (equal) return false
                slot = (slot + 1) and (slots.size - 1)
            }
            if ((size + 1) * 10 >= slots.size * 6) {
                growSlots()
                slot = hash(scratch, 0) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
            }
            val offset = size * scratch.size
            if (offset == keys.size) keys = keys.copyOf(keys.size * 2)
            scratch.copyInto(keys, offset)
            slots[slot] = ++size
            return true
        }

        private fun growSlots() {
            slots = IntArray(slots.size * 2)
            for (index in 0..<size) {
                var slot = hash(keys, index * scratch.size) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
                slots[slot] = index + 1
            }
        }

        private fun hash(values: IntArray, offset: Int): Int {
            var hash = 0
            for (index in scratch.indices) hash = Integer.rotateLeft(hash xor values[offset + index], 13) * -1640531527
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

    private class SolidTrianglePositions(initialSize: Int) {
        private val scratch = IntArray(9)
        private var keys = IntArray(maxOf(initialSize, 1) * scratch.size)
        private var slots = IntArray(it.unimi.dsi.fastutil.HashCommon.arraySize(maxOf(initialSize, 1), 0.65f))
        private var size = 0
        val retainedBytes: Int get() = (keys.size + slots.size + scratch.size) * Int.SIZE_BYTES
        fun isEmpty(): Boolean = size == 0

        fun clear() {
            slots.fill(0)
            size = 0
        }

        fun add(vertices: FloatArray, a: Int, b: Int, c: Int) {
            fillKey(vertices, a * 3, b * 3, c * 3)
            var slot = hash(scratch, 0) and (slots.size - 1)
            while (slots[slot] != 0) {
                if (matches((slots[slot] - 1) * scratch.size)) return
                slot = (slot + 1) and (slots.size - 1)
            }
            if ((size + 1) * 10 >= slots.size * 6) {
                growSlots()
                slot = hash(scratch, 0) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
            }
            val offset = size * scratch.size
            if (offset == keys.size) keys = keys.copyOf(keys.size * 2)
            scratch.copyInto(keys, offset)
            slots[slot] = ++size
        }

        fun contains(posUvLight: FloatArray, base: Int): Boolean {
            if (size == 0) return false
            fillKey(posUvLight, base, base + 3, base + 6)
            var slot = hash(scratch, 0) and (slots.size - 1)
            while (slots[slot] != 0) {
                if (matches((slots[slot] - 1) * scratch.size)) return true
                slot = (slot + 1) and (slots.size - 1)
            }
            return false
        }

        private fun fillKey(values: FloatArray, a: Int, b: Int, c: Int) {
            var first = a
            var second = b
            var third = c
            if (compareOffset(values, first, second) > 0) { val swap = first; first = second; second = swap }
            if (compareOffset(values, second, third) > 0) {
                val swap = second; second = third; third = swap
                if (compareOffset(values, first, second) > 0) { val next = first; first = second; second = next }
            }
            for (axis in 0..2) {
                scratch[axis] = coordBits(values[first + axis])
                scratch[3 + axis] = coordBits(values[second + axis])
                scratch[6 + axis] = coordBits(values[third + axis])
            }
        }

        private fun matches(offset: Int): Boolean {
            for (index in scratch.indices) if (keys[offset + index] != scratch[index]) return false
            return true
        }

        private fun growSlots() {
            slots = IntArray(slots.size * 2)
            for (index in 0..<size) {
                var slot = hash(keys, index * scratch.size) and (slots.size - 1)
                while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
                slots[slot] = index + 1
            }
        }

        private fun hash(values: IntArray, offset: Int): Int {
            var hash = 0
            for (index in scratch.indices) hash = Integer.rotateLeft(hash xor values[offset + index], 13) * -1640531527
            return it.unimi.dsi.fastutil.HashCommon.mix(hash)
        }

        private fun coordBits(value: Float): Int = if (value == 0f) 0 else value.toBits()

        private fun compareOffset(values: FloatArray, left: Int, right: Int): Int {
            for (axis in 0..2) {
                val comparison = values[left + axis].compareTo(values[right + axis])
                if (comparison != 0) return comparison
            }
            return 0
        }
    }

    companion object {
        const val OVERLAY_NORMAL_OFFSET = 2e-4f
    }
}

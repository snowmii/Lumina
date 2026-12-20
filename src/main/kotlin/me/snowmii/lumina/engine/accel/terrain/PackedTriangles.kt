package me.snowmii.lumina.engine.accel.terrain

import it.unimi.dsi.fastutil.HashCommon
import me.snowmii.lumina.engine.accel.TriangleRecord
import java.util.BitSet

class PackedTriangles(
    val count: Int,
    val posUvLight: FloatArray,
    val meta: IntArray,
    val rainCorners: ShortArray = ShortArray(0),
    private val pairedStarts: BitSet = BitSet(0),
    val lightLevels: ByteArray = ByteArray(0),
) {
    fun isEmpty(): Boolean = count == 0
    fun rainReach(index: Int): Int = if (index < rainCorners.size) rainCorners[index].toInt() and 0xFFFF else 0
    fun lightLevel(index: Int): Int =
        if (index < lightLevels.size) lightLevels[index].toInt() and 0xFF else TriangleRecord.DEFAULT_LIGHT_LEVEL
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
    private var metaCap = initialTris
    private var posUvLight = FloatArray(initialTris * PackedTriangles.FLOATS_PER_TRI)
    private var meta = IntArray(metaCap)
    private var rainCorners = ShortArray(metaCap)
    private var lightLevels = ByteArray(metaCap)
    private val keyScratch = IntArray(16)
    private val quadScratch = FloatArray(12)
    private val twinUvScratch = FloatArray(8)
    private val twinColorScratch = FloatArray(12)
    private val quadKeyScratch = IntArray(13)
    private val trianglePositions = IntTupleSet(16, initialTris)
    private val solidPositions = IntTupleSet(9, initialTris)
    private val quadSides = IntTupleSet(13, maxOf(initialTris / 2, 1))
    private var cutoutTwinCandidates = IntArray(maxOf(initialTris / 2, 16))
    private var cutoutTwinCandidateCount = 0
    private val overlayNormal = FloatArray(3)
    var count = 0
        private set

    internal val retainedBytes: Int
        get() = (posUvLight.size + meta.size) * Float.SIZE_BYTES +
            rainCorners.size * Short.SIZE_BYTES + lightLevels.size + pairedStarts.size() / Byte.SIZE_BITS +
            (keyScratch.size + quadScratch.size + twinUvScratch.size + twinColorScratch.size +
                quadKeyScratch.size + cutoutTwinCandidates.size) * Int.SIZE_BYTES +
            trianglePositions.retainedBytes + solidPositions.retainedBytes + quadSides.retainedBytes

    fun appendQuad(
        vertices: FloatArray, uvs: FloatArray, colors: FloatArray,
        opaque: Boolean, translucent: Boolean, emissionLevel: Float, cellIndex: Int,
        cutout: Boolean, thin: Boolean, faceFlags: Int, cornerRainReach: Int,
        allowBackFaceTwin: Boolean = false, inwardSubmerged: Boolean = false,
        lightLevel: Int = TriangleRecord.DEFAULT_LIGHT_LEVEL,
    ) {
        if (fillSortedQuadKey(
                vertices[0], vertices[1], vertices[2], vertices[3], vertices[4], vertices[5],
                vertices[6], vertices[7], vertices[8], vertices[9], vertices[10], vertices[11],
            )
        ) quadSides.add(quadKeyScratch)
        val first = count
        appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, emissionLevel, cellIndex, cutout, thin, faceFlags, cornerRainReach, lightLevel = lightLevel)
        appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, emissionLevel, cellIndex, cutout, thin,
            faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI, cornerRainReach, lightLevel = lightLevel)
        if (count == first + 2) {
            pairedStarts.set(first)
            if (cutout && allowBackFaceTwin) {
                if (cutoutTwinCandidateCount == cutoutTwinCandidates.size) cutoutTwinCandidates = cutoutTwinCandidates.copyOf(cutoutTwinCandidates.size * 2)
                cutoutTwinCandidates[cutoutTwinCandidateCount++] = (first shl 1) or if (inwardSubmerged) 1 else 0
            }
        }
    }

    fun appendTri(
        vertices: FloatArray, uvs: FloatArray, colors: FloatArray, a: Int, b: Int, c: Int,
        opaque: Boolean, translucent: Boolean, emissionLevel: Float, cellIndex: Int,
        cutout: Boolean = false, thin: Boolean = false, faceFlags: Int = 0, cornerRainReach: Int = 0, deduplicate: Boolean = true,
        lightLevel: Int = TriangleRecord.DEFAULT_LIGHT_LEVEL,
    ) {
        val isSolid = !translucent && !cutout
        if (deduplicate || isSolid) fillSortedTriangleKey(vertices, uvs, a, b, c)
        if (deduplicate && !trianglePositions.add(keyScratch)) return
        if (isSolid) solidPositions.add(keyScratch)
        if (count + 1 > metaCap) {
            metaCap = maxOf((count + 1) * 2, metaCap * 2, 64)
            posUvLight = posUvLight.copyOf(metaCap * PackedTriangles.FLOATS_PER_TRI)
            meta = meta.copyOf(metaCap)
            rainCorners = rainCorners.copyOf(metaCap)
            lightLevels = lightLevels.copyOf(metaCap)
        }
        val base = count * PackedTriangles.FLOATS_PER_TRI
        posUvLight[base] = vertices[a * 3]; posUvLight[base + 1] = vertices[a * 3 + 1]; posUvLight[base + 2] = vertices[a * 3 + 2]
        posUvLight[base + 3] = vertices[b * 3]; posUvLight[base + 4] = vertices[b * 3 + 1]; posUvLight[base + 5] = vertices[b * 3 + 2]
        posUvLight[base + 6] = vertices[c * 3]; posUvLight[base + 7] = vertices[c * 3 + 1]; posUvLight[base + 8] = vertices[c * 3 + 2]
        posUvLight[base + 9] = uvs[a * 2]; posUvLight[base + 10] = uvs[a * 2 + 1]
        posUvLight[base + 11] = uvs[b * 2]; posUvLight[base + 12] = uvs[b * 2 + 1]
        posUvLight[base + 13] = uvs[c * 2]; posUvLight[base + 14] = uvs[c * 2 + 1]
        posUvLight[base + 15] = emissionLevel
        for (ch in 0..2) posUvLight[base + 16 + ch] = (colors[a * 3 + ch] + colors[b * 3 + ch] + colors[c * 3 + ch]) / 3f
        meta[count] = cellIndex or (if (opaque) PackedTriangles.META_OPAQUE else 0) or
            (if (translucent) PackedTriangles.META_TRANSLUCENT else 0) or
            (if (cutout) PackedTriangles.META_CUTOUT else 0) or
            (if (thin) PackedTriangles.META_THIN else 0) or PackedTriangles.metaFaceFlags(faceFlags)
        lightLevels[count] = lightLevel.toByte()
        rainCorners[count++] = cornerRainReach.toShort()
    }

    fun duplicateSingleSidedCutouts() {
        for (idx in 0..<cutoutTwinCandidateCount) {
            val encoded = cutoutTwinCandidates[idx]
            val first = encoded ushr 1
            val base0 = first * PackedTriangles.FLOATS_PER_TRI
            val base1 = (first + 1) * PackedTriangles.FLOATS_PER_TRI
            if (!solidPositions.isEmpty()) {
                fillSortedPositionKey(posUvLight, base0, base0 + 3, base0 + 6)
                if (solidPositions.contains(keyScratch)) continue
            }
            if (!fillSortedQuadKey(
                    posUvLight[base0], posUvLight[base0 + 1], posUvLight[base0 + 2],
                    posUvLight[base0 + 3], posUvLight[base0 + 4], posUvLight[base0 + 5],
                    posUvLight[base0 + 6], posUvLight[base0 + 7], posUvLight[base0 + 8],
                    posUvLight[base1 + 3], posUvLight[base1 + 4], posUvLight[base1 + 5],
                )
            ) continue
            quadKeyScratch[12] = quadKeyScratch[12] xor 1
            if (quadSides.contains(quadKeyScratch)) continue
            quadSides.add(quadKeyScratch)
            twinUvScratch[0] = posUvLight[base0 + 9]; twinUvScratch[1] = posUvLight[base0 + 10]
            twinUvScratch[2] = posUvLight[base0 + 11]; twinUvScratch[3] = posUvLight[base0 + 12]
            twinUvScratch[4] = posUvLight[base0 + 13]; twinUvScratch[5] = posUvLight[base0 + 14]
            twinUvScratch[6] = posUvLight[base1 + 11]; twinUvScratch[7] = posUvLight[base1 + 12]
            val triMeta = meta[first]
            val cellIndex = PackedTriangles.cellIndex(triMeta)
            val thin = PackedTriangles.thin(triMeta)
            val baseFlags = PackedTriangles.faceFlags(triMeta) and (TriangleRecord.FLAG_QUAD_SECOND_TRI or TriangleRecord.FLAG_SUBMERGED).inv()
            val faceFlags = baseFlags or if ((encoded and 1) != 0) TriangleRecord.FLAG_SUBMERGED else 0
            val emission = posUvLight[base0 + 15]
            val reach = rainCorners[first].toInt() and 0xFFFF
            val reversedRain = (reach and 0x0F0F) or ((reach and 0x00F0) shl 8) or ((reach and 0xF000) ushr 8)
            val r0 = posUvLight[base0 + 16]; val g0 = posUvLight[base0 + 17]; val b0 = posUvLight[base0 + 18]
            val r1 = posUvLight[base1 + 16]; val g1 = posUvLight[base1 + 17]; val b1 = posUvLight[base1 + 18]
            val light = lightLevels[first].toInt() and 0xFF
            val twinFirst = count
            fillTwinColor(0, 6, 9, r1, g1, b1)
            appendTri(quadScratch, twinUvScratch, twinColorScratch, 0, 3, 2, false, false, emission, cellIndex, true, thin, faceFlags, reversedRain, lightLevel = light)
            fillTwinColor(0, 3, 6, r0, g0, b0)
            appendTri(quadScratch, twinUvScratch, twinColorScratch, 2, 1, 0, false, false, emission, cellIndex, true, thin,
                faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI, reversedRain, lightLevel = light)
            if (count == twinFirst + 2) pairedStarts.set(twinFirst)
        }
    }

    private fun fillTwinColor(v0: Int, v1: Int, v2: Int, r: Float, g: Float, b: Float) {
        twinColorScratch[v0] = r; twinColorScratch[v0 + 1] = g; twinColorScratch[v0 + 2] = b
        twinColorScratch[v1] = r; twinColorScratch[v1 + 1] = g; twinColorScratch[v1 + 2] = b
        twinColorScratch[v2] = r; twinColorScratch[v2 + 1] = g; twinColorScratch[v2 + 2] = b
    }

    fun offsetCoplanarOverlays(offset: Float = OVERLAY_NORMAL_OFFSET) {
        if (solidPositions.isEmpty()) return
        for (i in 0..<count) {
            if (!PackedTriangles.cutout(meta[i])) continue
            val base = i * PackedTriangles.FLOATS_PER_TRI
            fillSortedPositionKey(posUvLight, base, base + 3, base + 6)
            if (!solidPositions.contains(keyScratch)) continue
            TriangleRecord.geometricNormal(
                posUvLight[base], posUvLight[base + 1], posUvLight[base + 2],
                posUvLight[base + 3], posUvLight[base + 4], posUvLight[base + 5],
                posUvLight[base + 6], posUvLight[base + 7], posUvLight[base + 8], overlayNormal,
            )
            for (v in 0..2) {
                posUvLight[base + v * 3] += overlayNormal[0] * offset
                posUvLight[base + v * 3 + 1] += overlayNormal[1] * offset
                posUvLight[base + v * 3 + 2] += overlayNormal[2] * offset
            }
        }
    }

    fun clear() {
        count = 0; pairedStarts.clear(); trianglePositions.clear(); solidPositions.clear(); quadSides.clear(); cutoutTwinCandidateCount = 0
    }

    internal fun borrowHw(): PackedTriangles =
        if (count == 0) PackedTriangles.EMPTY else PackedTriangles(count, posUvLight, meta, rainCorners, pairedStarts, lightLevels)

    private fun fillSortedTriangleKey(vertices: FloatArray, uvs: FloatArray, a: Int, b: Int, c: Int) {
        var i0 = a; var i1 = b; var i2 = c; var parity = 0
        if (compareOffset(vertices, i0 * 3, i1 * 3) > 0) { val t = i0; i0 = i1; i1 = t; parity = parity xor 1 }
        if (compareOffset(vertices, i1 * 3, i2 * 3) > 0) {
            val t = i1; i1 = i2; i2 = t; parity = parity xor 1
            if (compareOffset(vertices, i0 * 3, i1 * 3) > 0) { val s = i0; i0 = i1; i1 = s; parity = parity xor 1 }
        }
        for (axis in 0..2) {
            keyScratch[axis] = coordBits(vertices[i0 * 3 + axis])
            keyScratch[3 + axis] = coordBits(vertices[i1 * 3 + axis])
            keyScratch[6 + axis] = coordBits(vertices[i2 * 3 + axis])
        }
        for (axis in 0..1) {
            keyScratch[9 + axis] = coordBits(uvs[i0 * 2 + axis])
            keyScratch[11 + axis] = coordBits(uvs[i1 * 2 + axis])
            keyScratch[13 + axis] = coordBits(uvs[i2 * 2 + axis])
        }
        keyScratch[15] = parity
    }

    private fun fillSortedPositionKey(values: FloatArray, a: Int, b: Int, c: Int) {
        var i0 = a; var i1 = b; var i2 = c
        if (compareOffset(values, i0, i1) > 0) { val t = i0; i0 = i1; i1 = t }
        if (compareOffset(values, i1, i2) > 0) {
            val t = i1; i1 = i2; i2 = t
            if (compareOffset(values, i0, i1) > 0) { val s = i0; i0 = i1; i1 = s }
        }
        for (axis in 0..2) {
            keyScratch[axis] = coordBits(values[i0 + axis])
            keyScratch[3 + axis] = coordBits(values[i1 + axis])
            keyScratch[6 + axis] = coordBits(values[i2 + axis])
        }
    }

    private fun fillSortedQuadKey(
        v0x: Float, v0y: Float, v0z: Float, v1x: Float, v1y: Float, v1z: Float,
        v2x: Float, v2y: Float, v2z: Float, v3x: Float, v3y: Float, v3z: Float,
    ): Boolean {
        val q = quadScratch
        q[0] = v0x; q[1] = v0y; q[2] = v0z; q[3] = v1x; q[4] = v1y; q[5] = v1z
        q[6] = v2x; q[7] = v2y; q[8] = v2z; q[9] = v3x; q[10] = v3y; q[11] = v3z
        val qnx = (v1y - v0y) * (v2z - v0z) - (v1z - v0z) * (v2y - v0y)
        val qny = (v1z - v0z) * (v2x - v0x) - (v1x - v0x) * (v2z - v0z)
        val qnz = (v1x - v0x) * (v2y - v0y) - (v1y - v0y) * (v2x - v0x)
        if (qnx * qnx + qny * qny + qnz * qnz <= 1e-12f) return false
        var s0 = 0; var s1 = 1; var s2 = 2; var s3 = 3
        if (compareOffset(q, s0 * 3, s1 * 3) > 0) { val t = s0; s0 = s1; s1 = t }
        if (compareOffset(q, s2 * 3, s3 * 3) > 0) { val t = s2; s2 = s3; s3 = t }
        if (compareOffset(q, s0 * 3, s2 * 3) > 0) { val t = s0; s0 = s2; s2 = t }
        if (compareOffset(q, s1 * 3, s3 * 3) > 0) { val t = s1; s1 = s3; s3 = t }
        if (compareOffset(q, s1 * 3, s2 * 3) > 0) { val t = s1; s1 = s2; s2 = t }
        val p0 = s0 * 3; val p1 = s1 * 3; val p2 = s2 * 3; val p3 = s3 * 3
        val r1x = q[p1] - q[p0]; val r1y = q[p1 + 1] - q[p0 + 1]; val r1z = q[p1 + 2] - q[p0 + 2]
        var r2x = q[p2] - q[p0]; var r2y = q[p2 + 1] - q[p0 + 1]; var r2z = q[p2 + 2] - q[p0 + 2]
        var rnx = r1y * r2z - r1z * r2y; var rny = r1z * r2x - r1x * r2z; var rnz = r1x * r2y - r1y * r2x
        if (rnx * rnx + rny * rny + rnz * rnz <= 1e-12f) {
            r2x = q[p3] - q[p0]; r2y = q[p3 + 1] - q[p0 + 1]; r2z = q[p3 + 2] - q[p0 + 2]
            rnx = r1y * r2z - r1z * r2y; rny = r1z * r2x - r1x * r2z; rnz = r1x * r2y - r1y * r2x
        }
        val dot = qnx * rnx + qny * rny + qnz * rnz
        if (dot == 0f) return false
        for (axis in 0..2) {
            quadKeyScratch[axis] = coordBits(q[p0 + axis]); quadKeyScratch[3 + axis] = coordBits(q[p1 + axis])
            quadKeyScratch[6 + axis] = coordBits(q[p2 + axis]); quadKeyScratch[9 + axis] = coordBits(q[p3 + axis])
        }
        quadKeyScratch[12] = if (dot > 0f) 1 else 0
        return true
    }

    private fun coordBits(value: Float): Int = if (value == 0f) 0 else value.toBits()

    private fun compareOffset(values: FloatArray, left: Int, right: Int): Int {
        for (axis in 0..2) values[left + axis].compareTo(values[right + axis]).let { if (it != 0) return it }
        return 0
    }

    private class IntTupleSet(private val arity: Int, initialSize: Int) {
        private var keys = IntArray(maxOf(initialSize, 1) * arity)
        private var slots = IntArray(HashCommon.arraySize(maxOf(initialSize, 1), 0.65f))
        private var size = 0
        val retainedBytes: Int get() = (keys.size + slots.size) * Int.SIZE_BYTES
        fun isEmpty(): Boolean = size == 0
        fun clear() { slots.fill(0); size = 0 }

        fun add(tuple: IntArray): Boolean {
            var slot = hash(tuple, 0) and (slots.size - 1)
            while (slots[slot] != 0) {
                if (matches((slots[slot] - 1) * arity, tuple)) return false
                slot = (slot + 1) and (slots.size - 1)
            }
            if ((size + 1) * 10 >= slots.size * 6) {
                slots = IntArray(slots.size * 2)
                for (i in 0..<size) {
                    var s = hash(keys, i * arity) and (slots.size - 1)
                    while (slots[s] != 0) s = (s + 1) and (slots.size - 1)
                    slots[s] = i + 1
                }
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
            for (i in 0..<arity) if (keys[offset + i] != tuple[i]) return false
            return true
        }

        private fun hash(values: IntArray, offset: Int): Int {
            var h = 0
            for (i in 0..<arity) h = Integer.rotateLeft(h xor values[offset + i], 13) * -1640531527
            return HashCommon.mix(h)
        }
    }

    companion object { const val OVERLAY_NORMAL_OFFSET = 2e-4f }
}

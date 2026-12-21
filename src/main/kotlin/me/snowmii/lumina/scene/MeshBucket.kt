package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.HashCommon
import java.util.BitSet
import kotlin.math.abs

internal fun writeTriangleRecord(
    records: IntArray, recordBase: Int, flags: Int,
    positions: FloatArray, a: Int, b: Int, c: Int,
    uvs: FloatArray, uvA: Int, uvB: Int, uvC: Int,
    tint: Int, emission: Float, normalScratch: FloatArray, skipTangent: Boolean = false,
) {
    TriangleRecord.geometricNormal(
        positions[a], positions[a + 1], positions[a + 2],
        positions[b], positions[b + 1], positions[b + 2],
        positions[c], positions[c + 1], positions[c + 2],
        normalScratch,
    )
    TriangleRecord.writePackedTint(
        records, recordBase, flags,
        uvs[uvA], uvs[uvA + 1], uvs[uvB], uvs[uvB + 1], uvs[uvC], uvs[uvC + 1],
        normalScratch[0], normalScratch[1], normalScratch[2], tint, emission,
    )
    if (!skipTangent) {
        TriangleRecord.writeTangent(records, recordBase, positions, a, b, c, uvs, uvA, uvB, uvC)
    }
}

class MeshBucket(
    val vertices: FloatArray,
    val records: IntArray,
    val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
    val opaqueQuadCount: Int = 0,
    val nonOpaqueQuadCount: Int = 0,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    val recordCount: Int get() = triangleCount - opaqueQuadCount - nonOpaqueQuadCount
    val isEmpty: Boolean get() = triangleCount == 0
    val vertexBytes: Long get() = triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
    val recordBytes: Long get() = recordCount.toLong() * TriangleRecord.BYTES

    internal val geometries: List<BlasGeometry>
        get() = buildList(2) {
            if (opaqueTriCount > 0) add(BlasGeometry(opaqueTriCount, true, opaqueQuadCount))
            if (nonOpaqueTriCount > 0) add(BlasGeometry(nonOpaqueTriCount, false, nonOpaqueQuadCount))
        }

    internal fun recordOffset(triangle: Int): Int {
        fun idx(p: Int, q: Int) = if (p < q * 2) p / 2 else p - q
        return if (triangle < opaqueTriCount) idx(triangle, opaqueQuadCount) * TriangleRecord.UINTS
        else (opaqueTriCount - opaqueQuadCount + idx(triangle - opaqueTriCount, nonOpaqueQuadCount)) * TriangleRecord.UINTS
    }

    internal fun sharedSecond(triangle: Int): Boolean =
        if (triangle < opaqueTriCount) triangle < opaqueQuadCount * 2 && triangle % 2 == 1
        else (triangle - opaqueTriCount).let { it < nonOpaqueQuadCount * 2 && it % 2 == 1 }

    internal fun flags(triangle: Int): Int =
        TriangleRecord.flags(records, recordOffset(triangle)).let {
            if (sharedSecond(triangle)) it or TriangleRecord.FLAG_QUAD_SECOND_TRI else it
        }

    internal fun packedUv(triangle: Int, corner: Int): Int =
        TriangleRecord.packedUv(records, recordOffset(triangle), corner, sharedSecond(triangle))

    internal fun isOpaque(triangle: Int): Boolean = triangle < opaqueTriCount
    internal fun isCutout(triangle: Int): Boolean =
        TriangleRecord.flags(records, recordOffset(triangle)) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT
    internal fun isTranslucent(triangle: Int): Boolean =
        TriangleRecord.flags(records, recordOffset(triangle)) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_TRANSLUCENT
    internal fun isThin(triangle: Int): Boolean =
        TriangleRecord.flags(records, recordOffset(triangle)) and TriangleRecord.FLAG_THIN != 0

    companion object {
        val EMPTY = MeshBucket(FloatArray(0), IntArray(0), 0, 0)
        const val FLOATS_PER_TRIANGLE = 9
        const val FLOATS_PER_QUAD = 18
        const val CORNER_REACH_BITS = 4
    }
}

class MeshBucketBuilder(initialTris: Int = 512) {
    private val pairedStarts = BitSet(initialTris)
    private val sharedStarts = BitSet(initialTris)
    private var capacity = initialTris
    private var vertices = FloatArray(capacity * MeshBucket.FLOATS_PER_TRIANGLE)
    private var records = IntArray(capacity * TriangleRecord.UINTS)
    private val keyScratch = IntArray(16)
    private val quadScratch = FloatArray(12)
    private val twinUvScratch = FloatArray(8)
    private val twinColorScratch = FloatArray(12)
    private val quadKeyScratch = IntArray(13)
    private val triUvs = FloatArray(6)
    private val normalScratch = FloatArray(3)
    private val trianglePositions = IntTupleSet(16, initialTris)
    private val solidPositions = IntTupleSet(9, initialTris)
    private val quadSides = IntTupleSet(13, maxOf(initialTris / 2, 1))
    private var cutoutTwinCandidates = IntArray(maxOf(initialTris / 2, 16))
    private var cutoutTwinCandidateCount = 0
    var count = 0
        private set

    internal val retainedBytes: Long
        get() = vertices.size.toLong() * Float.SIZE_BYTES +
            records.size.toLong() * Int.SIZE_BYTES +
            (pairedStarts.size() + sharedStarts.size()) / Byte.SIZE_BITS +
            (keyScratch.size + quadScratch.size + twinUvScratch.size + twinColorScratch.size +
                quadKeyScratch.size + triUvs.size + normalScratch.size + cutoutTwinCandidates.size).toLong() * Int.SIZE_BYTES +
            trianglePositions.retainedBytes + solidPositions.retainedBytes + quadSides.retainedBytes

    fun appendQuad(
        verts: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
        opaque: Boolean,
        translucent: Boolean,
        emissionLevel: Float,
        cutout: Boolean,
        thin: Boolean,
        faceFlags: Int,
        cornerRainReach: Int,
        allowBackFaceTwin: Boolean = false,
        inwardSubmerged: Boolean = false,
        lightLevel: Int = TriangleRecord.DEFAULT_LIGHT_LEVEL,
    ) {
        if (fillSortedQuadKey(
                verts[0], verts[1], verts[2], verts[3], verts[4], verts[5],
                verts[6], verts[7], verts[8], verts[9], verts[10], verts[11],
            )
        ) quadSides.add(quadKeyScratch)
        val first = count
        appendTri(verts, uvs, colors, 0, 1, 2, opaque, translucent, emissionLevel, cutout, thin, faceFlags, cornerRainReach, lightLevel = lightLevel)
        appendTri(
            verts, uvs, colors, 2, 3, 0, opaque, translucent, emissionLevel, cutout, thin,
            faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI, cornerRainReach, lightLevel = lightLevel,
        )
        if (count == first + 2) {
            pairedStarts.set(first)
            if (cutout && allowBackFaceTwin) {
                if (cutoutTwinCandidateCount == cutoutTwinCandidates.size) {
                    cutoutTwinCandidates = cutoutTwinCandidates.copyOf(cutoutTwinCandidates.size * 2)
                }
                cutoutTwinCandidates[cutoutTwinCandidateCount++] = (first shl 1) or if (inwardSubmerged) 1 else 0
            }
        }
    }

    fun appendTri(
        verts: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
        a: Int,
        b: Int,
        c: Int,
        opaque: Boolean,
        translucent: Boolean,
        emissionLevel: Float,
        cutout: Boolean = false,
        thin: Boolean = false,
        faceFlags: Int = 0,
        cornerRainReach: Int = 0,
        deduplicate: Boolean = true,
        lightLevel: Int = TriangleRecord.DEFAULT_LIGHT_LEVEL,
    ) {
        val layer = TriangleRecord.layerOf(translucent, cutout)
        val isSolid = layer == TriangleRecord.LAYER_SOLID
        if (deduplicate || isSolid) fillSortedTriangleKey(verts, uvs, a, b, c)
        if (deduplicate && !trianglePositions.add(keyScratch)) return
        if (isSolid) solidPositions.add(keyScratch)
        ensureCapacity(count + 1)
        val vb = count * MeshBucket.FLOATS_PER_TRIANGLE
        vertices[vb] = verts[a * 3]; vertices[vb + 1] = verts[a * 3 + 1]; vertices[vb + 2] = verts[a * 3 + 2]
        vertices[vb + 3] = verts[b * 3]; vertices[vb + 4] = verts[b * 3 + 1]; vertices[vb + 5] = verts[b * 3 + 2]
        vertices[vb + 6] = verts[c * 3]; vertices[vb + 7] = verts[c * 3 + 1]; vertices[vb + 8] = verts[c * 3 + 2]
        val rb = count * TriangleRecord.UINTS
        val allowedFaceFlags = when (layer) {
            TriangleRecord.LAYER_TRANSLUCENT -> TriangleRecord.TRANSLUCENT_FACE_FLAGS_MASK
            TriangleRecord.LAYER_CUTOUT -> TriangleRecord.CUTOUT_FACE_FLAGS_MASK
            else -> TriangleRecord.SOLID_FACE_FLAGS_MASK
        }
        require((faceFlags and allowedFaceFlags.inv()) == 0) {
            "Face flags 0x${faceFlags.toString(16)} incompatible with layer $layer"
        }
        val flags = layer or (faceFlags and allowedFaceFlags) or
            (if (thin && layer != TriangleRecord.LAYER_TRANSLUCENT) TriangleRecord.FLAG_THIN else 0) or
            (cornerRainReach shl Short.SIZE_BITS)
        val r = (colors[a * 3] + colors[b * 3] + colors[c * 3]) / 3f
        val g = (colors[a * 3 + 1] + colors[b * 3 + 1] + colors[c * 3 + 1]) / 3f
        val bl = (colors[a * 3 + 2] + colors[b * 3 + 2] + colors[c * 3 + 2]) / 3f
        val tint = (TriangleRecord.packUnorm4x8(r, g, bl, 0f) and 0x00FFFFFF) or ((lightLevel and 0xFF) shl 24)
        triUvs[0] = uvs[a * 2]; triUvs[1] = uvs[a * 2 + 1]
        triUvs[2] = uvs[b * 2]; triUvs[3] = uvs[b * 2 + 1]
        triUvs[4] = uvs[c * 2]; triUvs[5] = uvs[c * 2 + 1]
        writeTriangleRecord(
            records, rb, flags,
            vertices, vb, vb + 3, vb + 6,
            triUvs, 0, 2, 4,
            tint, emissionLevel, normalScratch,
        )
        count++
    }

    fun duplicateSingleSidedCutouts() {
        for (idx in 0..<cutoutTwinCandidateCount) {
            val encoded = cutoutTwinCandidates[idx]
            val first = encoded ushr 1
            val v0 = first * MeshBucket.FLOATS_PER_TRIANGLE
            val v1 = (first + 1) * MeshBucket.FLOATS_PER_TRIANGLE
            if (!solidPositions.isEmpty()) {
                fillSortedPositionKey(vertices, v0, v0 + 3, v0 + 6)
                if (solidPositions.contains(keyScratch)) continue
            }
            if (!fillSortedQuadKey(
                    vertices[v0], vertices[v0 + 1], vertices[v0 + 2],
                    vertices[v0 + 3], vertices[v0 + 4], vertices[v0 + 5],
                    vertices[v0 + 6], vertices[v0 + 7], vertices[v0 + 8],
                    vertices[v1 + 3], vertices[v1 + 4], vertices[v1 + 5],
                )
            ) continue
            quadKeyScratch[12] = quadKeyScratch[12] xor 1
            if (quadSides.contains(quadKeyScratch)) continue
            quadSides.add(quadKeyScratch)
            val r0 = first * TriangleRecord.UINTS
            val r1 = (first + 1) * TriangleRecord.UINTS
            val uv0 = TriangleRecord.packedUv(records, r0, 0)
            val uv1 = TriangleRecord.packedUv(records, r0, 1)
            val uv2 = TriangleRecord.packedUv(records, r0, 2)
            val uv3 = TriangleRecord.packedUv(records, r1, 1)
            twinUvScratch[0] = TriangleRecord.u(uv0); twinUvScratch[1] = TriangleRecord.v(uv0)
            twinUvScratch[2] = TriangleRecord.u(uv1); twinUvScratch[3] = TriangleRecord.v(uv1)
            twinUvScratch[4] = TriangleRecord.u(uv2); twinUvScratch[5] = TriangleRecord.v(uv2)
            twinUvScratch[6] = TriangleRecord.u(uv3); twinUvScratch[7] = TriangleRecord.v(uv3)
            val flags0 = TriangleRecord.flags(records, r0)
            val thin = flags0 and TriangleRecord.FLAG_THIN != 0
            val baseFlags = (flags0 and TriangleRecord.CUTOUT_FACE_FLAGS_MASK) and
                (TriangleRecord.FLAG_QUAD_SECOND_TRI or TriangleRecord.FLAG_SUBMERGED).inv()
            val faceFlags = baseFlags or if ((encoded and 1) != 0) TriangleRecord.FLAG_SUBMERGED else 0
            val emission = TriangleRecord.emission(records, r0)
            val reach = flags0 ushr Short.SIZE_BITS
            val reversedRain = (reach and 0x0F0F) or ((reach and 0x00F0) shl 8) or ((reach and 0xF000) ushr 8)
            val tint0 = TriangleRecord.tint(records, r0)
            val tint1 = TriangleRecord.tint(records, r1)
            val light = (tint0 ushr 24) and 0xFF
            val twinFirst = count
            fillTwinColor(0, 6, 9, tint1)
            appendTri(
                quadScratch, twinUvScratch, twinColorScratch, 0, 3, 2,
                opaque = false, translucent = false, emissionLevel = emission,
                cutout = true, thin = thin, faceFlags = faceFlags, cornerRainReach = reversedRain, lightLevel = light,
            )
            fillTwinColor(0, 3, 6, tint0)
            appendTri(
                quadScratch, twinUvScratch, twinColorScratch, 2, 1, 0,
                opaque = false, translucent = false, emissionLevel = emission,
                cutout = true, thin = thin, faceFlags = faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI,
                cornerRainReach = reversedRain, lightLevel = light,
            )
            if (count == twinFirst + 2) pairedStarts.set(twinFirst)
        }
    }

    fun offsetCoplanarOverlays(offset: Float = OVERLAY_NORMAL_OFFSET) {
        if (solidPositions.isEmpty()) return
        for (i in 0..<count) {
            if ((TriangleRecord.flags(records, i * TriangleRecord.UINTS) and TriangleRecord.LAYER_MASK) != TriangleRecord.LAYER_CUTOUT) {
                continue
            }
            val vb = i * MeshBucket.FLOATS_PER_TRIANGLE
            fillSortedPositionKey(vertices, vb, vb + 3, vb + 6)
            if (!solidPositions.contains(keyScratch)) continue
            TriangleRecord.geometricNormal(
                vertices[vb], vertices[vb + 1], vertices[vb + 2],
                vertices[vb + 3], vertices[vb + 4], vertices[vb + 5],
                vertices[vb + 6], vertices[vb + 7], vertices[vb + 8],
                normalScratch,
            )
            for (v in 0..2) {
                vertices[vb + v * 3] += normalScratch[0] * offset
                vertices[vb + v * 3 + 1] += normalScratch[1] * offset
                vertices[vb + v * 3 + 2] += normalScratch[2] * offset
            }
        }
    }

    fun build(): MeshBucket {
        if (count == 0) return MeshBucket.EMPTY
        sharedStarts.clear()
        var opaqueCount = 0
        var opaqueQuads = 0
        var nonOpaqueQuads = 0
        for (i in 0..<count) {
            val rb = i * TriangleRecord.UINTS
            val opaque = isOpaqueRecord(rb)
            if (opaque) opaqueCount++
            if (i > 0 && pairedStarts[i - 1] && opaque == isOpaqueRecord((i - 1) * TriangleRecord.UINTS) &&
                TriangleRecord.canShareQuad(records, rb - TriangleRecord.UINTS, rb)
            ) {
                sharedStarts.set(i - 1)
                if (opaque) opaqueQuads++ else nonOpaqueQuads++
            }
        }
        val outVerts = FloatArray(count * MeshBucket.FLOATS_PER_TRIANGLE)
        val outRecords = IntArray((count - opaqueQuads - nonOpaqueQuads) * TriangleRecord.UINTS)
        val result = MeshBucket(outVerts, outRecords, opaqueCount, count - opaqueCount, opaqueQuads, nonOpaqueQuads)
        var opP = 0
        var opT = opaqueQuads * 2
        var noP = opaqueCount
        var noT = opaqueCount + nonOpaqueQuads * 2
        for (i in 0..<count) {
            val rb = i * TriangleRecord.UINTS
            val sharedSecond = i > 0 && sharedStarts[i - 1]
            val paired = sharedSecond || sharedStarts[i]
            val out = if (isOpaqueRecord(rb)) {
                if (paired) opP++ else opT++
            } else {
                if (paired) noP++ else noT++
            }
            System.arraycopy(
                vertices, i * MeshBucket.FLOATS_PER_TRIANGLE,
                outVerts, out * MeshBucket.FLOATS_PER_TRIANGLE,
                MeshBucket.FLOATS_PER_TRIANGLE,
            )
            if (!sharedSecond) {
                System.arraycopy(records, rb, outRecords, result.recordOffset(out), TriangleRecord.UINTS)
            }
        }
        return result
    }

    fun clear() {
        count = 0
        pairedStarts.clear()
        sharedStarts.clear()
        trianglePositions.clear()
        solidPositions.clear()
        quadSides.clear()
        cutoutTwinCandidateCount = 0
    }

    private fun isOpaqueRecord(rb: Int): Boolean =
        (TriangleRecord.flags(records, rb) and TriangleRecord.LAYER_MASK) == TriangleRecord.LAYER_SOLID

    private fun ensureCapacity(needed: Int) {
        if (needed <= capacity) return
        capacity = maxOf(needed * 2, capacity * 2, 64)
        vertices = vertices.copyOf(capacity * MeshBucket.FLOATS_PER_TRIANGLE)
        records = records.copyOf(capacity * TriangleRecord.UINTS)
    }

    private fun fillTwinColor(v0: Int, v1: Int, v2: Int, tint: Int) {
        val r = (tint and 0xFF) / 255f
        val g = ((tint ushr 8) and 0xFF) / 255f
        val b = ((tint ushr 16) and 0xFF) / 255f
        twinColorScratch[v0] = r; twinColorScratch[v0 + 1] = g; twinColorScratch[v0 + 2] = b
        twinColorScratch[v1] = r; twinColorScratch[v1 + 1] = g; twinColorScratch[v1 + 2] = b
        twinColorScratch[v2] = r; twinColorScratch[v2 + 1] = g; twinColorScratch[v2 + 2] = b
    }

    private fun fillSortedTriangleKey(verts: FloatArray, uvs: FloatArray, a: Int, b: Int, c: Int) {
        var i0 = a; var i1 = b; var i2 = c; var parity = 0
        if (compareOffset(verts, i0 * 3, i1 * 3) > 0) { val t = i0; i0 = i1; i1 = t; parity = parity xor 1 }
        if (compareOffset(verts, i1 * 3, i2 * 3) > 0) {
            val t = i1; i1 = i2; i2 = t; parity = parity xor 1
            if (compareOffset(verts, i0 * 3, i1 * 3) > 0) { val s = i0; i0 = i1; i1 = s; parity = parity xor 1 }
        }
        for (axis in 0..2) {
            keyScratch[axis] = coordBits(verts[i0 * 3 + axis])
            keyScratch[3 + axis] = coordBits(verts[i1 * 3 + axis])
            keyScratch[6 + axis] = coordBits(verts[i2 * 3 + axis])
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
        val retainedBytes: Long get() = (keys.size.toLong() + slots.size) * Int.SIZE_BYTES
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

    companion object {
        const val OVERLAY_NORMAL_OFFSET = 2e-4f
    }
}

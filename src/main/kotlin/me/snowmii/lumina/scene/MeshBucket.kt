package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.scene.terrain.AtlasOpacityRegistry
import me.snowmii.lumina.scene.terrain.OpacityIndices
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.abs

private val QUAD_CORNERS = intArrayOf(0, 1, 2, 2, 3, 0)

class MeshBucket internal constructor(
    val vertices: FloatArray,
    val records: IntArray,
    val opaqueQuadCount: Int,
    val opaqueTriCount: Int,
    val nonOpaqueQuadCount: Int,
    val nonOpaqueTriCount: Int,
    opacityRegistry: AtlasOpacityRegistry? = null,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    val recordCount: Int get() = opaqueQuadCount + (opaqueTriCount - opaqueQuadCount * 2) + nonOpaqueQuadCount + (nonOpaqueTriCount - nonOpaqueQuadCount * 2)
    val hasSolid: Boolean get() = opaqueTriCount > 0
    val hasNonOpaque: Boolean get() = nonOpaqueTriCount > 0
    val opacity: OpacityIndices? = opacityRegistry?.buildIndices(this)

    fun recordOffset(tri: Int): Int {
        if (tri < opaqueTriCount) {
            val pair = tri ushr 1
            return (if (pair < opaqueQuadCount) pair else tri - opaqueQuadCount) * TriangleRecord.INTS
        }
        val nt = tri - opaqueTriCount
        val np = nt ushr 1
        val oRecs = opaqueTriCount - opaqueQuadCount
        return (oRecs + if (np < nonOpaqueQuadCount) np else nt - nonOpaqueQuadCount) * TriangleRecord.INTS
    }

    fun sharedSecond(tri: Int): Boolean =
        if (tri < opaqueTriCount) (tri ushr 1) < opaqueQuadCount && (tri and 1) != 0
        else ((tri - opaqueTriCount) ushr 1) < nonOpaqueQuadCount && ((tri - opaqueTriCount) and 1) != 0

    fun writePositions(out: ByteBuffer) {
        out.asFloatBuffer().put(vertices, 0, triangleCount * 9)
        out.position(out.position() + triangleCount * 36)
    }

    fun writeRecords(out: ByteBuffer) {
        val ints = recordCount * TriangleRecord.INTS
        out.asIntBuffer().put(records, 0, ints)
        out.position(out.position() + ints * 4)
    }

    companion object {
        val EMPTY = MeshBucket(FloatArray(0), IntArray(0), 0, 0, 0, 0)
    }
}

class MeshBucketBuilder {
    private val opaque = Part()
    private val nonOpaque = Part()
    private val normal = FloatArray(3)
    internal val layers = SurfaceLayers()
    /** Written where the light's number goes later, so triangles stay attributable until lights are numbered. */
    var ownerOrdinal = 0
    val isEmpty: Boolean get() = opaque.isEmpty && nonOpaque.isEmpty
    val opaqueQuadCount: Int get() = opaque.quadCount
    val opaqueTriCount: Int get() = opaque.quadCount * 2 + opaque.triCount
    val nonOpaqueQuadCount: Int get() = nonOpaque.quadCount
    val nonOpaqueTriCount: Int get() = nonOpaque.quadCount * 2 + nonOpaque.triCount
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    val recordCount: Int get() = opaque.quadCount + opaque.triCount + nonOpaque.quadCount + nonOpaque.triCount

    internal fun collectEmitters(
        collector: EmitterCollector, feature: Boolean, ownerByOrdinal: ((Int) -> LightOwner?)? = null,
    ) {
        if (!opaque.quadEmissive.isEmpty) collector.addIndices(opaque.qVerts, opaque.qRecs, opaque.quadEmissive, true, feature, ownerByOrdinal)
        if (!opaque.triEmissive.isEmpty) collector.addIndices(opaque.tVerts, opaque.tRecs, opaque.triEmissive, false, feature, ownerByOrdinal)
        if (!nonOpaque.quadEmissive.isEmpty) collector.addIndices(nonOpaque.qVerts, nonOpaque.qRecs, nonOpaque.quadEmissive, true, feature, ownerByOrdinal)
        if (!nonOpaque.triEmissive.isEmpty) collector.addIndices(nonOpaque.tVerts, nonOpaque.tRecs, nonOpaque.triEmissive, false, feature, ownerByOrdinal)
    }

    fun writePositions(out: ByteBuffer) {
        val fb = out.asFloatBuffer()
        opaque.writePositions(fb)
        nonOpaque.writePositions(fb)
        out.position(out.position() + triangleCount * 36)
    }

    fun writeRecords(out: ByteBuffer) {
        val ib = out.asIntBuffer()
        opaque.writeRecords(ib)
        nonOpaque.writeRecords(ib)
        out.position(out.position() + recordCount * TriangleRecord.BYTES)
    }

    fun clear() {
        opaque.clear(); nonOpaque.clear(); layers.clear()
    }

    fun contentEquals(other: MeshBucketBuilder): Boolean =
        opaque.contentEquals(other.opaque) && nonOpaque.contentEquals(other.nonOpaque)

    fun appendFrom(other: MeshBucketBuilder, ownerOrdinalOverride: Int) {
        opaque.appendFrom(other.opaque, ownerOrdinalOverride)
        nonOpaque.appendFrom(other.nonOpaque, ownerOrdinalOverride)
    }

    fun addQuad(
        verts: FloatArray, uvs: FloatArray, layer: Int,
        emission: Float = 0f, tintR: Float = 1f, tintG: Float = 1f, tintB: Float = 1f,
        thin: Boolean = false, faceFlags: Int = 0, rainReach: Int = 0, lightLevel: Int = TriangleRecord.DEFAULT_LIGHT_LEVEL,
        decal: Boolean = false,
    ) {
        val part = if (layer == TriangleRecord.LAYER_SOLID) opaque else nonOpaque
        TriangleRecord.geometricNormal(
            verts[0],
            verts[1],
            verts[2],
            verts[3],
            verts[4],
            verts[5],
            verts[6],
            verts[7],
            verts[8],
            normal,
        )
        val lift = maxOf(layers.below(verts), if (decal) 1 else 0) * SurfaceLayers.STEP
        val dx = normal[0] * lift
        val dy = normal[1] * lift
        val dz = normal[2] * lift
        if (isPlanarParallelogram(verts, uvs)) {
            val base = part.allocQuad(verts, dx, dy, dz)
            TriangleRecord.write(
                part.recs,
                base,
                layer,
                uvs[0],
                uvs[1],
                uvs[2],
                uvs[3],
                uvs[4],
                uvs[5],
                normal[0],
                normal[1],
                normal[2],
                emission,
                tintR,
                tintG,
                tintB,
                thin,
                faceFlags,
                rainReach,
                lightLevel,
            )
            TriangleRecord.writeTangent(part.recs, base, verts, 0, 3, 6, uvs, 0, 2, 4)
            part.stampEmissiveQuad(base, ownerOrdinal)
        } else {
            addTriangleRaw(
                part,
                verts,
                0,
                3,
                6,
                uvs,
                0,
                2,
                4,
                dx,
                dy,
                dz,
                layer,
                emission,
                tintR,
                tintG,
                tintB,
                thin,
                faceFlags,
                rainReach,
                lightLevel,
            )
            addTriangleRaw(
                part,
                verts,
                6,
                9,
                0,
                uvs,
                4,
                6,
                0,
                dx,
                dy,
                dz,
                layer,
                emission,
                tintR,
                tintG,
                tintB,
                thin,
                faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI,
                rainReach,
                lightLevel,
            )
        }
    }

    fun addFeatureQuad(
        verts: FloatArray, uvs: FloatArray, packedFlags: Int, packedTint: Int, emission: Float,
        nonOpaqueLayer: Boolean, layersBelow: Int = 0,
    ) {
        val part = if (nonOpaqueLayer) nonOpaque else opaque
        TriangleRecord.geometricNormal(
            verts[0],
            verts[1],
            verts[2],
            verts[3],
            verts[4],
            verts[5],
            verts[6],
            verts[7],
            verts[8],
            normal,
        )
        val lift = layersBelow * SurfaceLayers.STEP
        val dx = normal[0] * lift
        val dy = normal[1] * lift
        val dz = normal[2] * lift
        if (isPlanarParallelogram(verts, uvs)) {
            val base = part.allocQuad(verts, dx, dy, dz)
            TriangleRecord.writePackedTint(
                part.recs,
                base,
                packedFlags,
                uvs[0],
                uvs[1],
                uvs[2],
                uvs[3],
                uvs[4],
                uvs[5],
                normal[0],
                normal[1],
                normal[2],
                packedTint,
                emission,
            )
            TriangleRecord.writeTangent(part.recs, base, verts, 0, 3, 6, uvs, 0, 2, 4)
            part.stampEmissiveQuad(base, ownerOrdinal)
        } else {
            addFeatureTri(part, verts, 0, 3, 6, uvs, 0, 2, 4, dx, dy, dz, packedFlags, packedTint, emission)
            addFeatureTri(part, verts, 6, 9, 0, uvs, 4, 6, 0, dx, dy, dz, packedFlags, packedTint, emission)
        }
    }

    fun addFeatureTriangle(
        verts: FloatArray, a: Int, b: Int, c: Int, uvs: FloatArray, packedFlags: Int, packedTint: Int, emission: Float,
        nonOpaqueLayer: Boolean, layersBelow: Int = 0,
    ) {
        val ia = a * 3; val ib = b * 3; val ic = c * 3
        TriangleRecord.geometricNormal(
            verts[ia], verts[ia + 1], verts[ia + 2], verts[ib], verts[ib + 1], verts[ib + 2], verts[ic], verts[ic + 1], verts[ic + 2], normal,
        )
        val lift = layersBelow * SurfaceLayers.STEP
        addFeatureTri(
            if (nonOpaqueLayer) nonOpaque else opaque, verts, ia, ib, ic, uvs, a * 2, b * 2, c * 2,
            normal[0] * lift, normal[1] * lift, normal[2] * lift, packedFlags, packedTint, emission,
        )
    }

    fun build(opacityRegistry: AtlasOpacityRegistry? = null): MeshBucket {
        val oTri = opaque.quadCount * 2 + opaque.triCount
        val nTri = nonOpaque.quadCount * 2 + nonOpaque.triCount
        if (oTri == 0 && nTri == 0) return MeshBucket.EMPTY
        val verts = FloatArray((oTri + nTri) * 9)
        val recs =
            IntArray((opaque.quadCount + opaque.triCount + nonOpaque.quadCount + nonOpaque.triCount) * TriangleRecord.INTS)
        var vc = 0
        var rc = 0
        opaque.copyTo(verts, vc, recs, rc).let { (nv, nr) -> vc = nv; rc = nr }
        nonOpaque.copyTo(verts, vc, recs, rc)
        return MeshBucket(verts, recs, opaque.quadCount, oTri, nonOpaque.quadCount, nTri, opacityRegistry)
    }

    private fun addTriangleRaw(
        part: Part, verts: FloatArray, a: Int, b: Int, c: Int, uvs: FloatArray, ua: Int, ub: Int, uc: Int,
        dx: Float, dy: Float, dz: Float, layer: Int, em: Float, tr: Float, tg: Float, tb: Float,
        thin: Boolean, faceFlags: Int, rainReach: Int, lightLevel: Int,
    ) {
        TriangleRecord.geometricNormal(
            verts[a] + dx,
            verts[a + 1] + dy,
            verts[a + 2] + dz,
            verts[b] + dx,
            verts[b + 1] + dy,
            verts[b + 2] + dz,
            verts[c] + dx,
            verts[c + 1] + dy,
            verts[c + 2] + dz,
            normal,
        )
        val base = part.allocTri(verts, a, b, c, dx, dy, dz)
        TriangleRecord.write(
            part.recs,
            base,
            layer,
            uvs[ua],
            uvs[ua + 1],
            uvs[ub],
            uvs[ub + 1],
            uvs[uc],
            uvs[uc + 1],
            normal[0],
            normal[1],
            normal[2],
            em,
            tr,
            tg,
            tb,
            thin,
            faceFlags,
            rainReach,
            lightLevel,
        )
        TriangleRecord.writeTangent(part.recs, base, verts, a, b, c, uvs, ua, ub, uc)
        part.stampEmissiveTri(base, ownerOrdinal)
    }

    private fun addFeatureTri(
        part: Part, verts: FloatArray, a: Int, b: Int, c: Int, uvs: FloatArray, ua: Int, ub: Int, uc: Int,
        dx: Float, dy: Float, dz: Float, flags: Int, tint: Int, em: Float,
    ) {
        TriangleRecord.geometricNormal(
            verts[a] + dx,
            verts[a + 1] + dy,
            verts[a + 2] + dz,
            verts[b] + dx,
            verts[b + 1] + dy,
            verts[b + 2] + dz,
            verts[c] + dx,
            verts[c + 1] + dy,
            verts[c + 2] + dz,
            normal,
        )
        val base = part.allocTri(verts, a, b, c, dx, dy, dz)
        TriangleRecord.writePackedTint(
            part.recs,
            base,
            flags,
            uvs[ua],
            uvs[ua + 1],
            uvs[ub],
            uvs[ub + 1],
            uvs[uc],
            uvs[uc + 1],
            normal[0],
            normal[1],
            normal[2],
            tint,
            em,
        )
        TriangleRecord.writeTangent(part.recs, base, verts, a, b, c, uvs, ua, ub, uc)
        part.stampEmissiveTri(base, ownerOrdinal)
    }

    private fun isPlanarParallelogram(v: FloatArray, uv: FloatArray): Boolean {
        for (i in 0..2) if (abs(v[9 + i] - (v[i] + v[6 + i] - v[3 + i])) > RAY_ORIGIN_EPSILON / 2) return false
        return TriangleRecord.packUv(uv[6], uv[7]) ==
            (TriangleRecord.packUv(uv[0], uv[1]) xor TriangleRecord.packUv(uv[2], uv[3]) xor TriangleRecord.packUv(
                uv[4],
                uv[5],
            ))
    }

    private class Part {
        var qVerts = FloatArray(0)
        var qRecs = IntArray(0)
        var quadCount = 0
        var tVerts = FloatArray(0)
        var tRecs = IntArray(0)
        var triCount = 0
        val quadEmissive = IntArrayList()
        val triEmissive = IntArrayList()
        var recs: IntArray = qRecs
        val isEmpty: Boolean get() = quadCount + triCount == 0

        fun clear() {
            quadCount = 0; triCount = 0; quadEmissive.clear(); triEmissive.clear()
        }

        fun stampEmissiveQuad(base: Int, ownerOrdinal: Int) {
            val emHalf = qRecs[base + TriangleRecord.EMISSION_WORD]
            if (emHalf in 1..<0x7C00) {
                if (ownerOrdinal != 0) TriangleRecord.setEmitterOrdinal(qRecs, base, ownerOrdinal)
                quadEmissive.add(quadCount - 1)
            }
        }

        fun stampEmissiveTri(base: Int, ownerOrdinal: Int) {
            val emHalf = tRecs[base + TriangleRecord.EMISSION_WORD]
            if (emHalf in 1..<0x7C00) {
                if (ownerOrdinal != 0) TriangleRecord.setEmitterOrdinal(tRecs, base, ownerOrdinal)
                triEmissive.add(triCount - 1)
            }
        }

        fun allocQuad(v: FloatArray, dx: Float, dy: Float, dz: Float): Int {
            val vb = quadCount * 18
            val rb = quadCount * TriangleRecord.INTS
            if (qVerts.size < vb + 18) qVerts = qVerts.copyOf(maxOf(vb + 18, qVerts.size * 2, 18 * 16))
            if (qRecs.size < rb + TriangleRecord.INTS) qRecs =
                qRecs.copyOf(maxOf(rb + TriangleRecord.INTS, qRecs.size * 2, TriangleRecord.INTS * 16))
            for (k in 0..<6) {
                val s = QUAD_CORNERS[k] * 3
                val d = vb + k * 3
                qVerts[d] = v[s] + dx; qVerts[d + 1] = v[s + 1] + dy; qVerts[d + 2] = v[s + 2] + dz
            }
            quadCount++; recs = qRecs; return rb
        }

        fun allocTri(v: FloatArray, a: Int, b: Int, c: Int, dx: Float, dy: Float, dz: Float): Int {
            val vb = triCount * 9
            val rb = triCount * TriangleRecord.INTS
            if (tVerts.size < vb + 9) tVerts = tVerts.copyOf(maxOf(vb + 9, tVerts.size * 2, 9 * 16))
            if (tRecs.size < rb + TriangleRecord.INTS) tRecs =
                tRecs.copyOf(maxOf(rb + TriangleRecord.INTS, tRecs.size * 2, TriangleRecord.INTS * 16))
            tVerts[vb] = v[a] + dx; tVerts[vb + 1] = v[a + 1] + dy; tVerts[vb + 2] = v[a + 2] + dz
            tVerts[vb + 3] = v[b] + dx; tVerts[vb + 4] = v[b + 1] + dy; tVerts[vb + 5] = v[b + 2] + dz
            tVerts[vb + 6] = v[c] + dx; tVerts[vb + 7] = v[c + 1] + dy; tVerts[vb + 8] = v[c + 2] + dz
            triCount++; recs = tRecs; return rb
        }

        fun writePositions(out: FloatBuffer) {
            if (quadCount > 0) out.put(qVerts, 0, quadCount * 18)
            if (triCount > 0) out.put(tVerts, 0, triCount * 9)
        }

        fun writeRecords(out: IntBuffer) {
            if (quadCount > 0) out.put(qRecs, 0, quadCount * TriangleRecord.INTS)
            if (triCount > 0) out.put(tRecs, 0, triCount * TriangleRecord.INTS)
        }

        fun copyTo(outV: FloatArray, vOff: Int, outR: IntArray, rOff: Int): Pair<Int, Int> {
            val qv = quadCount * 18
            val tv = triCount * 9
            qVerts.copyInto(outV, vOff, 0, qv); tVerts.copyInto(outV, vOff + qv, 0, tv)
            val qr = quadCount * TriangleRecord.INTS
            val tr = triCount * TriangleRecord.INTS
            qRecs.copyInto(outR, rOff, 0, qr); tRecs.copyInto(outR, rOff + qr, 0, tr)
            return (vOff + qv + tv) to (rOff + qr + tr)
        }

        fun contentEquals(other: Part): Boolean {
            if (quadCount != other.quadCount || triCount != other.triCount) return false
            if (!java.util.Arrays.equals(qVerts, 0, quadCount * 18, other.qVerts, 0, quadCount * 18)) return false
            if (!java.util.Arrays.equals(qRecs, 0, quadCount * TriangleRecord.INTS, other.qRecs, 0, quadCount * TriangleRecord.INTS)) return false
            if (!java.util.Arrays.equals(tVerts, 0, triCount * 9, other.tVerts, 0, triCount * 9)) return false
            return java.util.Arrays.equals(tRecs, 0, triCount * TriangleRecord.INTS, other.tRecs, 0, triCount * TriangleRecord.INTS)
        }

        fun appendFrom(other: Part, ownerOrdinalOverride: Int) {
            if (other.quadCount > 0) {
                val baseQuad = quadCount
                val addV = other.quadCount * 18
                val addR = other.quadCount * TriangleRecord.INTS
                val vb = baseQuad * 18
                val rb = baseQuad * TriangleRecord.INTS
                if (qVerts.size < vb + addV) qVerts = qVerts.copyOf(maxOf(vb + addV, qVerts.size * 2, 18 * 16))
                if (qRecs.size < rb + addR) qRecs = qRecs.copyOf(maxOf(rb + addR, qRecs.size * 2, TriangleRecord.INTS * 16))
                other.qVerts.copyInto(qVerts, vb, 0, addV)
                other.qRecs.copyInto(qRecs, rb, 0, addR)
                for (i in 0..<other.quadEmissive.size) {
                    val dstIdx = baseQuad + other.quadEmissive.getInt(i)
                    val rec = dstIdx * TriangleRecord.INTS
                    if ((qRecs[rec + TriangleRecord.EMISSION_WORD] ushr 16) != 0) {
                        TriangleRecord.setEmitterOrdinal(qRecs, rec, ownerOrdinalOverride)
                    }
                    quadEmissive.add(dstIdx)
                }
                quadCount += other.quadCount
                recs = qRecs
            }
            if (other.triCount > 0) {
                val baseTri = triCount
                val addV = other.triCount * 9
                val addR = other.triCount * TriangleRecord.INTS
                val vb = baseTri * 9
                val rb = baseTri * TriangleRecord.INTS
                if (tVerts.size < vb + addV) tVerts = tVerts.copyOf(maxOf(vb + addV, tVerts.size * 2, 9 * 16))
                if (tRecs.size < rb + addR) tRecs = tRecs.copyOf(maxOf(rb + addR, tRecs.size * 2, TriangleRecord.INTS * 16))
                other.tVerts.copyInto(tVerts, vb, 0, addV)
                other.tRecs.copyInto(tRecs, rb, 0, addR)
                for (i in 0..<other.triEmissive.size) {
                    val dstIdx = baseTri + other.triEmissive.getInt(i)
                    val rec = dstIdx * TriangleRecord.INTS
                    if ((tRecs[rec + TriangleRecord.EMISSION_WORD] ushr 16) != 0) {
                        TriangleRecord.setEmitterOrdinal(tRecs, rec, ownerOrdinalOverride)
                    }
                    triEmissive.add(dstIdx)
                }
                triCount += other.triCount
                recs = tRecs
            }
        }
    }
}

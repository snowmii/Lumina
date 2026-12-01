package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.gi.sectionNeeAtTriangles
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import java.util.BitSet
import kotlin.math.floor
import kotlin.math.sqrt

data class SectionAccelArrays(
    val vertices: FloatArray, val attrs: IntArray, val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
    val opaqueQuadCount: Int = 0,
    val nonOpaqueQuadCount: Int = 0,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount

    internal fun recordOffset(triangle: Int): Int {
        if (triangle < opaqueTriCount) return recordIndex(triangle, opaqueQuadCount) * TriangleRecord.UINTS
        val local = triangle - opaqueTriCount
        return (opaqueTriCount - opaqueQuadCount + recordIndex(local, nonOpaqueQuadCount)) * TriangleRecord.UINTS
    }

    internal fun sharedSecond(triangle: Int): Boolean = if (triangle < opaqueTriCount) {
        sharedSecond(triangle, opaqueQuadCount)
    } else {
        sharedSecond(triangle - opaqueTriCount, nonOpaqueQuadCount)
    }

    private fun recordIndex(primitive: Int, quads: Int): Int =
        if (primitive < quads * 2) primitive / 2 else primitive - quads

    private fun sharedSecond(primitive: Int, quads: Int): Boolean = primitive < quads * 2 && primitive % 2 == 1

    internal fun flags(triangle: Int): Int {
        val flags = TriangleRecord.flags(attrs, recordOffset(triangle))
        return if (sharedSecond(triangle)) flags or TriangleRecord.FLAG_QUAD_SECOND_TRI else flags
    }

    fun mayContainGlass(): Boolean {
        if (attrs.isEmpty()) return true
        for (t in opaqueTriCount until triangleCount) {
            if (flags(t) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_TRANSLUCENT) return true
        }
        return false
    }
    companion object { val EMPTY = SectionAccelArrays(FloatArray(0), IntArray(0), 0, 0) }
}

internal data class BlasGeometry(
    val triangleCount: Int,
    val opaque: Boolean,
    val quadCount: Int = 0,
    val textureIndex: Int = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
    val flags: Int = 0,
) {
    val recordBytes: Long get() = (triangleCount - quadCount) * TriangleRecord.BYTES.toLong()
}

internal class PreparedBlas(val vertices: FloatArray, val geometries: List<BlasGeometry>) {
    val triangleCount: Int get() = geometries.sumOf { it.triangleCount }
}

internal fun prepareBlas(accel: SectionAccelArrays): PreparedBlas {
    val geometries = buildList {
        if (accel.opaqueTriCount > 0) add(BlasGeometry(accel.opaqueTriCount, true, accel.opaqueQuadCount))
        if (accel.nonOpaqueTriCount > 0) add(BlasGeometry(accel.nonOpaqueTriCount, false, accel.nonOpaqueQuadCount))
    }
    return PreparedBlas(accel.vertices, geometries)
}

internal class SectionPackScratch {
    var records = IntArray(0)
        private set
    val sharedStarts = BitSet()
    val normal = FloatArray(3)
    val retainedBytes: Long get() = records.size * Int.SIZE_BYTES.toLong() +
        sharedStarts.size() / Byte.SIZE_BITS + normal.size * Float.SIZE_BYTES

    fun recordsFor(triangleCount: Int): IntArray {
        val needed = triangleCount * TriangleRecord.UINTS
        if (records.size < needed) records = IntArray(maxOf(needed, records.size * 2))
        return records
    }
}

internal fun packSectionBuild(
    key: Long,
    packed: PackedTriangles,
    visibilityMask: Long = ALL_FACES_VISIBLE,
    scratch: SectionPackScratch = SectionPackScratch(),
): SectionBuildPacket {
    val accel = packHwSectionAccel(packed, scratch)
    val prepared = prepareBlas(accel)
    val opacity = if (accel.triangleCount == 0 || !BlasSizer.micromapsEnabled) OpacityMicromapData.EMPTY
        else OpacityMicromapData.bake(prepared, accel, AtlasAlphaMask.current)
    val sizing = BlasSizer.querySizing(prepared.geometries, opacity)
    return SectionBuildPacket(key, accel.attrs, prepared, sizing, opacity, sectionNeeAtTriangles(accel),
        glass = accel.triangleCount != 0 && accel.mayContainGlass(), visibilityMask = visibilityMask)
}

internal fun emitterCell(v: FloatArray, b: Int): Int {
    val e1x = v[b + 3] - v[b]; val e1y = v[b + 4] - v[b + 1]; val e1z = v[b + 5] - v[b + 2]
    val e2x = v[b + 6] - v[b]; val e2y = v[b + 7] - v[b + 1]; val e2z = v[b + 8] - v[b + 2]
    val nx = e1y * e2z - e1z * e2y; val ny = e1z * e2x - e1x * e2z; val nz = e1x * e2y - e1y * e2x
    val length = sqrt(nx * nx + ny * ny + nz * nz)
    if (!(length > 1.0e-6f)) return -1
    val cx = floor((v[b] + v[b + 3] + v[b + 6]) / 3f - nx / length * 0.01f).toInt()
    val cy = floor((v[b + 1] + v[b + 4] + v[b + 7]) / 3f - ny / length * 0.01f).toInt()
    val cz = floor((v[b + 2] + v[b + 5] + v[b + 8]) / 3f - nz / length * 0.01f).toInt()
    if (cx !in 0..15 || cy !in 0..15 || cz !in 0..15) return -1
    return cx + cy * 16 + cz * 256
}

internal fun packHwSectionAccel(
    packed: PackedTriangles,
    scratch: SectionPackScratch = SectionPackScratch(),
): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0
    var opaqueQuads = 0
    var nonOpaqueQuads = 0
    val triangles = scratch.recordsFor(packed.count)
    val sharedStarts = scratch.sharedStarts
    sharedStarts.clear()
    val normal = scratch.normal
    val d = packed.posUvLight
    for (i in 0..<packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val meta = packed.meta[i]
        val opaque = PackedTriangles.opaque(meta)
        if (opaque) opaqueCount++
        val record = i * TriangleRecord.UINTS
        TriangleRecord.geometricNormal(
            d[base], d[base + 1], d[base + 2],
            d[base + 3], d[base + 4], d[base + 5],
            d[base + 6], d[base + 7], d[base + 8],
            normal,
        )
        TriangleRecord.write(
            triangles,
            record,
            TriangleRecord.layerOf(PackedTriangles.translucent(meta), PackedTriangles.cutout(meta)),
            d[base + 9], d[base + 10],
            d[base + 11], d[base + 12],
            d[base + 13], d[base + 14],
            normal[0], normal[1], normal[2],
            emissionLevel = d[base + 15],
            tintR = d[base + 16], tintG = d[base + 17], tintB = d[base + 18],
            thin = PackedTriangles.thin(meta),
            faceFlags = PackedTriangles.faceFlags(meta),
            rainReach = packed.rainReach(i),
        )
        TriangleRecord.writeTangent(triangles, record, d, base)
        if (i > 0 && packed.startsPair(i - 1) && opaque == PackedTriangles.opaque(packed.meta[i - 1]) &&
            TriangleRecord.canShareQuad(triangles, record - TriangleRecord.UINTS, record)
        ) {
            sharedStarts.set(i - 1)
            if (opaque) opaqueQuads++ else nonOpaqueQuads++
        }
    }
    val vertices = FloatArray(packed.count * 9)
    val attrs = IntArray((packed.count - opaqueQuads - nonOpaqueQuads) * TriangleRecord.UINTS)
    val accel = SectionAccelArrays(vertices, attrs, opaqueCount, packed.count - opaqueCount, opaqueQuads, nonOpaqueQuads)
    var opaquePrefix = 0
    var opaqueTail = opaqueQuads * 2
    var nonOpaquePrefix = opaqueCount
    var nonOpaqueTail = opaqueCount + nonOpaqueQuads * 2
    for (i in 0..<packed.count) {
        val sharedSecond = i > 0 && sharedStarts[i - 1]
        val paired = sharedSecond || sharedStarts[i]
        val out = if (PackedTriangles.opaque(packed.meta[i])) {
            if (paired) opaquePrefix++ else opaqueTail++
        } else {
            if (paired) nonOpaquePrefix++ else nonOpaqueTail++
        }
        System.arraycopy(d, i * PackedTriangles.FLOATS_PER_TRI, vertices, out * 9, 9)
        if (!sharedSecond) {
            System.arraycopy(triangles, i * TriangleRecord.UINTS, attrs, accel.recordOffset(out), TriangleRecord.UINTS)
        }
    }
    return accel
}

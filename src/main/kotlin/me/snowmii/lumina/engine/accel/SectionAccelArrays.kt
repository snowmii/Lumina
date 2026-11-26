package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.gi.sectionNeeAtTriangles
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import kotlin.math.floor
import kotlin.math.sqrt

data class SectionAccelArrays(
    val vertices: FloatArray, val attrs: IntArray, val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    fun mayContainGlass(): Boolean {
        if (attrs.isEmpty()) return true
        for (t in opaqueTriCount until triangleCount) {
            if (attrs[t * TriangleRecord.UINTS + 6] and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_TRANSLUCENT) return true
        }
        return false
    }
    companion object { val EMPTY = SectionAccelArrays(FloatArray(0), IntArray(0), 0, 0) }
}

data class PreparedBlas(val vertices: FloatArray, val opaqueTriCount: Int, val geometryCounts: IntArray) {
    val triangleCount: Int get() = geometryCounts.sum()
    companion object { val EMPTY = PreparedBlas(FloatArray(0), 0, IntArray(0)) }
}

internal fun prepareBlas(accel: SectionAccelArrays): PreparedBlas {
    val counts = when {
        accel.opaqueTriCount > 0 && accel.nonOpaqueTriCount > 0 -> intArrayOf(accel.opaqueTriCount, accel.nonOpaqueTriCount)
        accel.opaqueTriCount > 0 -> intArrayOf(accel.opaqueTriCount)
        else -> intArrayOf(accel.nonOpaqueTriCount)
    }
    return PreparedBlas(accel.vertices, accel.opaqueTriCount, counts)
}

internal fun packSectionBuild(key: Long, packed: PackedTriangles): SectionBuildPacket {
    val accel = packHwSectionAccel(packed)
    val prepared = prepareBlas(accel)
    val opacity = if (accel.triangleCount == 0 || !BlasSizer.micromapsEnabled) OpacityMicromapData.EMPTY
        else OpacityMicromapData.bake(prepared, accel, AtlasAlphaMask.current)
    val sizing = BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount, opacity)
    return SectionBuildPacket(key, accel, prepared, sizing, opacity, sectionNeeAtTriangles(accel))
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

internal fun packHwSectionAccel(packed: PackedTriangles): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0
    var nonOpaqueCount = 0
    for (i in 0..<packed.count) {
        if (PackedTriangles.opaque(packed.meta[i])) opaqueCount++ else nonOpaqueCount++
    }
    val vertices = FloatArray((opaqueCount + nonOpaqueCount) * 9)
    val attrs = IntArray((opaqueCount + nonOpaqueCount) * TriangleRecord.UINTS)
    val normal = FloatArray(3)
    val atlas = AtlasAlphaMask.current
    var opaqueIndex = 0
    var nonOpaqueIndex = opaqueCount
    for (i in 0..<packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val d = packed.posUvLight
        val meta = packed.meta[i]
        val opaque = PackedTriangles.opaque(meta)
        val out = if (opaque) opaqueIndex++ else nonOpaqueIndex++
        System.arraycopy(d, base, vertices, out * 9, 9)
        TriangleRecord.geometricNormal(
            d[base], d[base + 1], d[base + 2],
            d[base + 3], d[base + 4], d[base + 5],
            d[base + 6], d[base + 7], d[base + 8],
            normal,
        )
        TriangleRecord.write(
            attrs,
            out * TriangleRecord.UINTS,
            TriangleRecord.layerOf(PackedTriangles.translucent(meta), PackedTriangles.cutout(meta)),
            d[base + 9], d[base + 10],
            d[base + 11], d[base + 12],
            d[base + 13], d[base + 14],
            normal[0], normal[1], normal[2],
            emissionLevel = d[base + 15],
            tintR = d[base + 16], tintG = d[base + 17], tintB = d[base + 18],
            thin = PackedTriangles.thin(meta),
            faceFlags = PackedTriangles.faceFlags(meta),
            texelsPerBlock = TriangleRecord.texelsPerBlock(d, base, atlas.width, atlas.height),
            rainReach = packed.rainReach(i),
        )
        TriangleRecord.writeTangent(attrs, out * TriangleRecord.UINTS, d, base)
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

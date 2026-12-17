package me.snowmii.lumina.engine.accel.terrain

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.engine.accel.BlasKind
import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.BlasSizing
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.material.opacity.AtlasAlphaMask
import me.snowmii.lumina.engine.material.opacity.OpacityLayout
import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import me.snowmii.lumina.vk.accel.TriangleRange
import me.snowmii.lumina.vk.memory.DeviceBuffer
import java.util.BitSet

data class SectionAccelArrays(
    val vertices: FloatArray, val attrs: IntArray, val opaqueTriCount: Int, val nonOpaqueTriCount: Int,
    val opaqueQuadCount: Int = 0, val nonOpaqueQuadCount: Int = 0,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    val recordCount: Int get() = triangleCount - opaqueQuadCount - nonOpaqueQuadCount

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
        TriangleRecord.flags(attrs, recordOffset(triangle)).let { if (sharedSecond(triangle)) it or TriangleRecord.FLAG_QUAD_SECOND_TRI else it }

    fun mayContainGlass(): Boolean =
        (opaqueTriCount until triangleCount).any { flags(it) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_TRANSLUCENT }

    companion object {
        val EMPTY = SectionAccelArrays(FloatArray(0), IntArray(0), 0, 0)
        const val POSITION_FLOATS = (TerrainLayout.TRIANGLE_VERTEX_BYTES / Float.SIZE_BYTES).toInt()
    }
}

internal data class BlasGeometry(
    override val triangleCount: Int,
    override val opaque: Boolean,
    val quadCount: Int = 0,
    val textureIndex: Int = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
    val flags: Int = 0,
) : TriangleRange {
    val recordBytes: Long get() = (triangleCount - quadCount) * TriangleRecord.BYTES.toLong()
}

internal class SectionPackScratch {
    var records = IntArray(0)
        private set
    var vertices = FloatArray(0)
        private set
    var attrs = IntArray(0)
        private set
    val sharedStarts = BitSet()
    val normal = FloatArray(3)
    val retainedBytes: Long
        get() = (records.size.toLong() + vertices.size + attrs.size) * Int.SIZE_BYTES +
            sharedStarts.size() / Byte.SIZE_BITS + normal.size * Float.SIZE_BYTES

    fun recordsFor(tris: Int): IntArray = grow(records, tris * TriangleRecord.UINTS).also { records = it }
    fun attrsFor(recs: Int): IntArray = grow(attrs, recs * TriangleRecord.UINTS).also { attrs = it }
    fun verticesFor(tris: Int): FloatArray {
        val needed = tris * SectionAccelArrays.POSITION_FLOATS
        if (vertices.size < needed) vertices = FloatArray(maxOf(needed, vertices.size * 2))
        return vertices
    }
    private fun grow(array: IntArray, needed: Int): IntArray = if (array.size >= needed) array else IntArray(maxOf(needed, array.size * 2))
}

internal fun packSectionBuild(
    key: Long, packed: PackedTriangles, scratch: SectionPackScratch = SectionPackScratch(),
): SectionBuildPacket {
    val accel = packHwSectionAccel(packed, scratch)
    if (accel.triangleCount == 0) return SectionBuildPacket.empty(key)
    val level = BlasSizer.maxMicromapLevel
    val opacity = if (level == 0) OpacityMicromapData.EMPTY else OpacityMicromapData.bake(accel, AtlasAlphaMask.current, level)
    return SectionBuildPacket.stage(key, accel, opacity, SectionLights.collect(key, accel), accel.mayContainGlass())
}

internal fun packHwSectionAccel(packed: PackedTriangles, scratch: SectionPackScratch = SectionPackScratch()): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0; var opaqueQuads = 0; var nonOpaqueQuads = 0
    val triangles = scratch.recordsFor(packed.count)
    val sharedStarts = scratch.sharedStarts.also { it.clear() }
    val normal = scratch.normal
    val d = packed.posUvLight
    for (i in 0..<packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val meta = packed.meta[i]
        val opaque = PackedTriangles.opaque(meta)
        if (opaque) opaqueCount++
        val record = i * TriangleRecord.UINTS
        TriangleRecord.geometricNormal(d[base], d[base + 1], d[base + 2], d[base + 3], d[base + 4], d[base + 5], d[base + 6], d[base + 7], d[base + 8], normal)
        TriangleRecord.write(
            triangles, record, TriangleRecord.layerOf(PackedTriangles.translucent(meta), PackedTriangles.cutout(meta)),
            d[base + 9], d[base + 10], d[base + 11], d[base + 12], d[base + 13], d[base + 14], normal[0], normal[1], normal[2],
            emissionLevel = d[base + 15], tintR = d[base + 16], tintG = d[base + 17], tintB = d[base + 18],
            thin = PackedTriangles.thin(meta), faceFlags = PackedTriangles.faceFlags(meta), rainReach = packed.rainReach(i),
        )
        TriangleRecord.writeTangent(triangles, record, d, base)
        if (i > 0 && packed.startsPair(i - 1) && opaque == PackedTriangles.opaque(packed.meta[i - 1]) &&
            TriangleRecord.canShareQuad(triangles, record - TriangleRecord.UINTS, record)
        ) {
            sharedStarts.set(i - 1)
            if (opaque) opaqueQuads++ else nonOpaqueQuads++
        }
    }
    val accel = SectionAccelArrays(
        scratch.verticesFor(packed.count), scratch.attrsFor(packed.count - opaqueQuads - nonOpaqueQuads),
        opaqueCount, packed.count - opaqueCount, opaqueQuads, nonOpaqueQuads,
    )
    var opP = 0; var opT = opaqueQuads * 2; var noP = opaqueCount; var noT = opaqueCount + nonOpaqueQuads * 2
    for (i in 0..<packed.count) {
        val sharedSecond = i > 0 && sharedStarts[i - 1]
        val paired = sharedSecond || sharedStarts[i]
        val out = if (PackedTriangles.opaque(packed.meta[i])) { if (paired) opP++ else opT++ } else { if (paired) noP++ else noT++ }
        System.arraycopy(d, i * PackedTriangles.FLOATS_PER_TRI, accel.vertices, out * SectionAccelArrays.POSITION_FLOATS, SectionAccelArrays.POSITION_FLOATS)
        if (!sharedSecond) System.arraycopy(triangles, i * TriangleRecord.UINTS, accel.attrs, accel.recordOffset(out), TriangleRecord.UINTS)
    }
    return accel
}

internal class SectionBuildPacket private constructor(
    val key: Long, private val staging: DeviceBuffer?, val geometries: List<BlasGeometry>,
    val recordBytes: Long, val vertexBytes: Long, val opacity: OpacityLayout,
    val sizing: BlasSizing, private val emitters: IntArray, val lights: SectionLights, val glass: Boolean,
) : AutoCloseable {
    var closed = false
        private set
    val empty: Boolean get() = staging == null
    val stagedBytes: Long get() = staging?.size() ?: 0L
    val positionsOffset: Long get() = recordBytes
    val opacityOffset: Long get() = recordBytes + vertexBytes
    val stagingHandle: Long
        get() { check(!closed); return checkNotNull(staging).handle() }

    fun remapEmitters(ordinals: IntArray) {
        check(!closed)
        val host = checkNotNull(staging).mapped()
        for (pair in emitters.indices step 2) {
            val word = emitters[pair + 1]
            val ord = word ushr Short.SIZE_BITS
            if (ord in 1..ordinals.size) host.putInt(TriangleRecord.emissionByteOffset(emitters[pair]), TriangleRecord.withEmitterOrdinal(word, ordinals[ord - 1]))
        }
    }

    override fun close() {
        closed = true; staging?.close()
    }

    companion object {
        fun empty(key: Long) = SectionBuildPacket(
            key, null, emptyList(), 0L, 0L, OpacityLayout.EMPTY, BlasSizing.EMPTY, IntArray(0), SectionLights.EMPTY, false,
        )

        fun stage(
            key: Long, accel: SectionAccelArrays, opacity: OpacityMicromapData, lights: SectionLights, glass: Boolean,
        ): SectionBuildPacket {
            val recordWords = accel.recordCount * TriangleRecord.UINTS
            val posFloats = accel.triangleCount * SectionAccelArrays.POSITION_FLOATS
            val recordBytes = recordWords * Int.SIZE_BYTES.toLong()
            val vertexBytes = posFloats * Float.SIZE_BYTES.toLong()
            val geometries = accel.geometries
            val staging = BlasSizer.createStaging(recordBytes + vertexBytes + opacity.layout.indexBytes)
            try {
                staging.mapped(0L, recordBytes).asIntBuffer().put(accel.attrs, 0, recordWords)
                staging.mapped(recordBytes, vertexBytes).asFloatBuffer().put(accel.vertices, 0, posFloats)
                if (!opacity.layout.isEmpty) {
                    opacity.writeIndices(staging.mapped(recordBytes + vertexBytes, opacity.layout.indexBytes))
                }
                val sizing = if (opacity.layout.isEmpty) BlasSizer.querySizing(geometries, BlasKind.TERRAIN) else BlasSizing.EMPTY
                val pairs = IntArrayList()
                for (r in 0 until accel.recordCount) {
                    val base = r * TriangleRecord.UINTS
                    if (TriangleRecord.emitterOrdinal(accel.attrs, base) != 0) {
                        pairs.add(r); pairs.add(TriangleRecord.emissionWord(accel.attrs, base))
                    }
                }
                return SectionBuildPacket(key, staging, geometries, recordBytes, vertexBytes, opacity.layout, sizing,
                    pairs.toIntArray(), lights, glass)
            } catch (failure: Throwable) {
                staging.close(); throw failure
            }
        }
    }
}

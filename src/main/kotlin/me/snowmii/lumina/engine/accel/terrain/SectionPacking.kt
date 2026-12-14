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
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleRange
import me.snowmii.lumina.vk.memory.DeviceBuffer
import net.minecraft.client.renderer.chunk.VisibilitySet
import org.lwjgl.vulkan.VK10
import net.minecraft.core.Direction
import java.nio.ByteBuffer
import java.util.*

data class SectionAccelArrays(
    val vertices: FloatArray, val attrs: IntArray, val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
    val opaqueQuadCount: Int = 0,
    val nonOpaqueQuadCount: Int = 0,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    val recordCount: Int get() = triangleCount - opaqueQuadCount - nonOpaqueQuadCount

    internal val geometries: List<BlasGeometry>
        get() = buildList {
            if (opaqueTriCount > 0) add(BlasGeometry(opaqueTriCount, true, opaqueQuadCount))
            if (nonOpaqueTriCount > 0) add(BlasGeometry(nonOpaqueTriCount, false, nonOpaqueQuadCount))
        }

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
        for (t in opaqueTriCount until triangleCount) {
            if (flags(t) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_TRANSLUCENT) return true
        }
        return false
    }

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

/** One mesher worker's reused arrays: the section is packed and read here, then written once into its packet. */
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

    fun recordsFor(triangleCount: Int): IntArray {
        records = grown(records, triangleCount * TriangleRecord.UINTS)
        return records
    }

    fun verticesFor(triangleCount: Int): FloatArray {
        val needed = triangleCount * SectionAccelArrays.POSITION_FLOATS
        if (vertices.size < needed) vertices = FloatArray(maxOf(needed, vertices.size * 2))
        return vertices
    }

    fun attrsFor(recordCount: Int): IntArray {
        attrs = grown(attrs, recordCount * TriangleRecord.UINTS)
        return attrs
    }

    private fun grown(array: IntArray, needed: Int): IntArray =
        if (array.size >= needed) array else IntArray(maxOf(needed, array.size * 2))
}

/** Packs, bakes and collects a section in [scratch] on the calling worker, then stages it for the render thread. */
internal fun packSectionBuild(
    key: Long,
    packed: PackedTriangles,
    visibilityMask: Long = ALL_FACES_VISIBLE,
    scratch: SectionPackScratch = SectionPackScratch(),
): SectionBuildPacket {
    val accel = packHwSectionAccel(packed, scratch)
    if (accel.triangleCount == 0) return SectionBuildPacket.empty(key, visibilityMask)
    val micromapLevel = BlasSizer.maxMicromapLevel
    val opacity = if (micromapLevel == 0) OpacityMicromapData.EMPTY
    else OpacityMicromapData.bake(accel, AtlasAlphaMask.current, micromapLevel)
    val lights = SectionLights.collect(key, accel)
    return SectionBuildPacket.stage(key, accel, opacity, lights, accel.mayContainGlass(), visibilityMask)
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
    val vertices = scratch.verticesFor(packed.count)
    val attrs = scratch.attrsFor(packed.count - opaqueQuads - nonOpaqueQuads)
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
        System.arraycopy(d, i * PackedTriangles.FLOATS_PER_TRI, vertices, out * SectionAccelArrays.POSITION_FLOATS,
            SectionAccelArrays.POSITION_FLOATS)
        if (!sharedSecond) {
            System.arraycopy(triangles, i * TriangleRecord.UINTS, attrs, accel.recordOffset(out), TriangleRecord.UINTS)
        }
    }
    return accel
}

private const val DIRECTION_COUNT = 6
internal const val ALL_FACES_VISIBLE: Long = (1L shl (DIRECTION_COUNT * DIRECTION_COUNT)) - 1L

internal fun packVisibilitySet(set: VisibilitySet): Long {
    var mask = 0L
    val dirs = Direction.entries
    for (from in dirs) {
        val base = from.ordinal * DIRECTION_COUNT
        for (to in dirs) {
            if (set.visibilityBetween(from, to)) mask = mask or (1L shl (base + to.ordinal))
        }
    }
    return mask
}

internal fun hasAnyVisibilityTo(mask: Long, face: Direction): Boolean {
    val target = face.ordinal
    for (from in 0 until DIRECTION_COUNT) {
        if ((mask and (1L shl (from * DIRECTION_COUNT + target))) != 0L) return true
    }
    return false
}

/**
 * A section ready to land: its records, positions and micromap input written once into [staging], plus what sizing,
 * building and landing need. Whoever drops it closes it; closing frees the staging buffer.
 */
internal class SectionBuildPacket private constructor(
    val key: Long,
    private val staging: DeviceBuffer?,
    val geometries: List<BlasGeometry>,
    val recordBytes: Long,
    val vertexBytes: Long,
    val opacity: OpacityLayout,
    private var micromap: OpacityMicromap?,
    val kind: BlasKind,
    val sizing: BlasSizing,
    /** Record index and emission word of every glowing record, in pairs. */
    private val emitters: IntArray,
    val lights: SectionLights,
    val glass: Boolean,
    val visibilityMask: Long,
) : AutoCloseable {
    var closed = false
        private set
    val empty: Boolean get() = staging == null
    val stagedBytes: Long get() = staging?.size() ?: 0L
    val positionsOffset: Long get() = recordBytes
    val opacityOffset: Long get() = recordBytes + vertexBytes
    val stagingHandle: Long
        get() {
            check(!closed) { "section packet already closed" }
            return checkNotNull(staging) { "empty section packet has no staging" }.handle()
        }

    /** Moves each glowing record from light ordinal n to `ordinals[n - 1]`, writing only the changed words. */
    fun remapEmitters(ordinals: IntArray) {
        check(!closed) { "section packet already closed" }
        val host = checkNotNull(staging).mapped()
        for (pair in emitters.indices step 2) {
            val word = emitters[pair + 1]
            val ordinal = word ushr Short.SIZE_BITS
            if (ordinal !in 1..ordinals.size) continue
            host.putInt(TriangleRecord.emissionByteOffset(emitters[pair]), TriangleRecord.withEmitterOrdinal(word, ordinals[ordinal - 1]))
        }
    }

    /** Hands the micromap to the BLAS that lands from this packet; the packet no longer closes it. */
    fun takeMicromap(): OpacityMicromap? = micromap.also { micromap = null }

    override fun close() {
        closed = true
        staging?.close()
        micromap?.close()
        micromap = null
    }

    companion object {
        fun empty(key: Long, visibilityMask: Long) = SectionBuildPacket(
            key, null, emptyList(), 0L, 0L, OpacityLayout.EMPTY, null, BlasKind.TERRAIN, BlasSizing.EMPTY, IntArray(0), SectionLights.EMPTY,
            false, visibilityMask,
        )

        fun stage(
            key: Long, accel: SectionAccelArrays, opacity: OpacityMicromapData, lights: SectionLights, glass: Boolean,
            visibilityMask: Long,
        ): SectionBuildPacket {
            val recordWords = accel.recordCount * TriangleRecord.UINTS
            val positionFloats = accel.triangleCount * SectionAccelArrays.POSITION_FLOATS
            return stage(
                key, BlasKind.TERRAIN, accel.geometries, recordWords * Int.SIZE_BYTES.toLong(), positionFloats * Float.SIZE_BYTES.toLong(),
                opacity, emitters(accel), lights, glass, visibilityMask,
            ) { records, positions ->
                records.asIntBuffer().put(accel.attrs, 0, recordWords)
                positions.asFloatBuffer().put(accel.vertices, 0, positionFloats)
            }
        }

        /**
         * Allocates staging and creates the micromap, then sizes the BLAS with it; [write] fills the records and the
         * positions, each a little-endian view of its own range. Everything here is safe off the render thread.
         */
        fun stage(
            key: Long, kind: BlasKind, geometries: List<BlasGeometry>, recordBytes: Long, vertexBytes: Long,
            opacity: OpacityMicromapData = OpacityMicromapData.EMPTY, emitters: IntArray = IntArray(0),
            lights: SectionLights = SectionLights.EMPTY, glass: Boolean = false, visibilityMask: Long = ALL_FACES_VISIBLE,
            write: (records: ByteBuffer, positions: ByteBuffer) -> Unit,
        ): SectionBuildPacket {
            val staging = BlasSizer.createStaging(recordBytes + vertexBytes + opacity.layout.uploadBytes)
            var micromap: OpacityMicromap? = null
            try {
                write(staging.mapped(0L, recordBytes), staging.mapped(recordBytes, vertexBytes))
                if (!opacity.layout.isEmpty) {
                    opacity.write(staging.mapped(recordBytes + vertexBytes, opacity.layout.uploadBytes))
                    micromap = BlasSizer.createMicromap(opacity.layout)
                }
                val sizing = BlasSizer.querySizing(geometries, kind, opacity.layout, micromap?.handle ?: VK10.VK_NULL_HANDLE)
                return SectionBuildPacket(
                    key, staging, geometries, recordBytes, vertexBytes, opacity.layout, micromap, kind, sizing, emitters, lights,
                    glass, visibilityMask,
                )
            } catch (failure: Throwable) {
                micromap?.close()
                staging.close()
                throw failure
            }
        }

        private fun emitters(accel: SectionAccelArrays): IntArray {
            val pairs = IntArrayList()
            for (record in 0 until accel.recordCount) {
                val base = record * TriangleRecord.UINTS
                if (TriangleRecord.emitterOrdinal(accel.attrs, base) == 0) continue
                pairs.add(record)
                pairs.add(TriangleRecord.emissionWord(accel.attrs, base))
            }
            return pairs.toIntArray()
        }
    }
}

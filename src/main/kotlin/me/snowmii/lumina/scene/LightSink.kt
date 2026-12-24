package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.ints.IntArrayList
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

internal class EmissiveQuads {
    var count = 0; private set
    val floats = FloatArray(2 * EmitterFaces.FLOAT_STRIDE)
    val ints = IntArray(2 * EmitterFaces.INT_STRIDE)
    private val p = FloatArray(18)
    private val t = FloatArray(12)

    fun clear() {
        count = 0
    }

    fun recordCorner(i: Int, verts: FloatArray, base: Int, packedUv: Int, vScale: Float) {
        p[i * 3] = verts[base]; p[i * 3 + 1] = verts[base + 1]; p[i * 3 + 2] = verts[base + 2]
        t[i * 2] = TriangleRecord.u(packedUv); t[i * 2 + 1] = TriangleRecord.v(packedUv) * vScale
    }

    fun lone(level: Float, tint: Int, texInfo: Int, cutout: Boolean) = emit(0, 1, 2, true, level, tint, texInfo, cutout)

    fun pair(level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        var own = -1
        for (a in 0..2) if (!same(a, 3) && !same(a, 4) && !same(a, 5)) { own = a; break }
        var other = -1
        if (own >= 0) for (b in 3..5) if (!same(0, b) && !same(1, b) && !same(2, b)) { other = b; break }
        if (own >= 0 && other >= 0) {
            val s1 = (own + 1) % 3
            val s2 = (own + 2) % 3
            val rounding = maxOf(
                abs(p[s1 * 3] - p[s2 * 3]), abs(p[s1 * 3 + 1] - p[s2 * 3 + 1]), abs(p[s1 * 3 + 2] - p[s2 * 3 + 2]),
            ) * STORED_EDGE_ROUNDING
            if (abs(p[other * 3] - (p[s1 * 3] + p[s2 * 3] - p[own * 3])) <= rounding &&
                abs(p[other * 3 + 1] - (p[s1 * 3 + 1] + p[s2 * 3 + 1] - p[own * 3 + 1])) <= rounding &&
                abs(p[other * 3 + 2] - (p[s1 * 3 + 2] + p[s2 * 3 + 2] - p[own * 3 + 2])) <= rounding &&
                t[other * 2] == t[s1 * 2] + t[s2 * 2] - t[own * 2] &&
                t[other * 2 + 1] == t[s1 * 2 + 1] + t[s2 * 2 + 1] - t[own * 2 + 1]
            ) {
                emit(own, s1, s2, false, level, tint, texInfo, cutout); return
            }
        }
        emit(0, 1, 2, true, level, tint, texInfo, cutout); emit(3, 4, 5, true, level, tint, texInfo, cutout)
    }

    private fun same(a: Int, b: Int) = p[a * 3] == p[b * 3] && p[a * 3 + 1] == p[b * 3 + 1] && p[a * 3 + 2] == p[b * 3 + 2]

    private fun emit(o: Int, s1: Int, s2: Int, lone: Boolean, level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        val ox = p[o * 3]; val oy = p[o * 3 + 1]; val oz = p[o * 3 + 2]
        val e1x = p[s1 * 3] - ox; val e1y = p[s1 * 3 + 1] - oy; val e1z = p[s1 * 3 + 2] - oz
        val e2x = p[s2 * 3] - ox; val e2y = p[s2 * 3 + 1] - oy; val e2z = p[s2 * 3 + 2] - oz
        val nx = e1y * e2z - e1z * e2y; val ny = e1z * e2x - e1x * e2z; val nz = e1x * e2y - e1y * e2x
        val area = sqrt(nx * nx + ny * ny + nz * nz)
        val u = t[o * 2]; val v = t[o * 2 + 1]
        val du1 = t[s1 * 2] - u; val dv1 = t[s1 * 2 + 1] - v
        val du2 = t[s2 * 2] - u; val dv2 = t[s2 * 2 + 1] - v
        val det = du1 * dv2 - dv1 * du2
        if (!(area > 0f) || !area.isFinite() || det == 0f || !det.isFinite()) return
        val tiles = ceil(v + maxOf(0f, dv1, dv2, if (lone) 0f else dv1 + dv2)).toInt().coerceIn(1, MAX_TILES)
        val fo = count * EmitterFaces.FLOAT_STRIDE
        floats[fo] = ox; floats[fo + 1] = oy; floats[fo + 2] = oz
        floats[fo + 3] = e1x; floats[fo + 4] = e1y; floats[fo + 5] = e1z
        floats[fo + 6] = e2x; floats[fo + 7] = e2y; floats[fo + 8] = e2z
        floats[fo + 9] = u; floats[fo + 10] = v
        floats[fo + 11] = du1; floats[fo + 12] = dv1; floats[fo + 13] = du2; floats[fo + 14] = dv2
        floats[fo + 15] = level
        val io = count * EmitterFaces.INT_STRIDE
        ints[io] = tint; ints[io + 1] = texInfo
        ints[io + 2] = (if (cutout) CUTOUT else 0) or (if (lone) LONE else 0) or (tiles - 1 shl TILES_SHIFT)
        count++
    }

    companion object {
        /** Half floats, which place a texture pixel on a face, keep 11 bits. */
        private const val STORED_EDGE_ROUNDING = 1f / (1 shl 11)
        const val LONE = 1 shl 4
        const val CUTOUT = 1 shl 5
        const val TILES_SHIFT = 7
        const val MAX_TILES = 1 shl 9
        const val GRAYSCALE_TEX = 1 shl 24
        const val PARTICLE_TEX = 1 shl 25
        const val MATERIAL_TEXTURES_TEX = 1 shl 26
        const val BLOCK_ATLAS_MATERIAL_TEX = 1 shl 27
        const val TERRAIN_TEX = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX or BLOCK_ATLAS_MATERIAL_TEX
    }
}

internal fun featureEmitterTexInfo(packedMaterial: Int): Int {
    val tex = TriangleRecord.featureTextureIndex(packedMaterial)
    val f = TriangleRecord.featureMaterialFlags(packedMaterial)
    var info = tex
    if (f and TerrainLayout.GRAYSCALE_TEXTURE_FLAG != 0) info = info or EmissiveQuads.GRAYSCALE_TEX
    if (f and TerrainLayout.VERTEX_ALPHA_FLAG != 0) info = info or EmissiveQuads.PARTICLE_TEX
    if (f and TerrainLayout.MATERIAL_TEXTURES_FLAG != 0) info = info or EmissiveQuads.MATERIAL_TEXTURES_TEX
    else if (tex == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX && f and (TerrainLayout.PARTICLE_FLAG or TerrainLayout.GRAYSCALE_TEXTURE_FLAG) == 0) {
        info = info or EmissiveQuads.BLOCK_ATLAS_MATERIAL_TEX
    }
    return info
}

class EmitterFaces(val count: Int, val floats: FloatArray, val ints: IntArray) {
    private val hash = 31 * floats.contentHashCode() + ints.contentHashCode()

    fun lone(i: Int) = ints[i * INT_STRIDE + FLAGS] and EmissiveQuads.LONE != 0
    fun tiles(i: Int) = (ints[i * INT_STRIDE + FLAGS] ushr EmissiveQuads.TILES_SHIFT and EmissiveQuads.MAX_TILES - 1) + 1

    /** How far face [i] reaches back along unit direction ([nx], [ny], [nz]). */
    fun backmost(i: Int, nx: Float, ny: Float, nz: Float): Float {
        val f = i * FLOAT_STRIDE
        val a = floats[f + 3] * nx + floats[f + 4] * ny + floats[f + 5] * nz
        val b = floats[f + 6] * nx + floats[f + 7] * ny + floats[f + 8] * nz
        return floats[f] * nx + floats[f + 1] * ny + floats[f + 2] * nz + minOf(0f, a, b, if (lone(i)) 0f else a + b)
    }

    override fun equals(other: Any?): Boolean = other === this || (
        other is EmitterFaces && count == other.count && hash == other.hash &&
            floats.contentEquals(other.floats) && ints.contentEquals(other.ints)
        )

    override fun hashCode(): Int = hash

    companion object {
        const val FLOAT_STRIDE = 16
        const val TINT = 0
        const val TEXTURE = 1
        const val FLAGS = 2
        const val INT_STRIDE = 3
    }
}

/** What a light belongs to. The same owner is the same light, even after going dark or while being pushed. */
data class LightOwner(val kind: Kind, val id: Long, val part: Int = 0) {
    enum class Kind { BLOCK, BLOCK_ENTITY, ENTITY }
}

data class SurfaceLight(val owner: LightOwner, val origin: BlockPos, val faces: EmitterFaces)

class SectionEmitters(val lights: List<SurfaceLight>) {
    companion object {
        val EMPTY = SectionEmitters(emptyList())

        internal fun collect(anchor: BlockPos, collect: EmitterCollector.() -> Unit): SectionEmitters =
            EmitterCollector().collect(anchor, collect)
    }
}

/** Groups glowing triangles into one light per owner and writes each light's place in the list into its triangles. */
internal class EmitterCollector {
    private class Group {
        var bx = 0; var by = 0; var bz = 0; var count = 0
        var floats = FloatArray(4 * EmitterFaces.FLOAT_STRIDE)
        var ints = IntArray(4 * EmitterFaces.INT_STRIDE)
        val stampMesh = IntArrayList(4)
        val stampRec = IntArrayList(4)

        fun reset(bx: Int, by: Int, bz: Int) {
            this.bx = bx; this.by = by; this.bz = bz; count = 0; stampMesh.clear(); stampRec.clear()
        }

        fun append(quads: EmissiveQuads, dx: Float, dy: Float, dz: Float) {
            val add = quads.count
            val nf = (count + add) * EmitterFaces.FLOAT_STRIDE
            if (floats.size < nf) floats = floats.copyOf(maxOf(nf, floats.size * 2))
            val ni = (count + add) * EmitterFaces.INT_STRIDE
            if (ints.size < ni) ints = ints.copyOf(maxOf(ni, ints.size * 2))
            val fo = count * EmitterFaces.FLOAT_STRIDE
            quads.floats.copyInto(floats, fo, 0, add * EmitterFaces.FLOAT_STRIDE)
            quads.ints.copyInto(ints, count * EmitterFaces.INT_STRIDE, 0, add * EmitterFaces.INT_STRIDE)
            for (k in 0..<add) {
                val o = fo + k * EmitterFaces.FLOAT_STRIDE
                floats[o] += dx; floats[o + 1] += dy; floats[o + 2] += dz
            }
            count += add
        }
    }

    private var anchorX = 0; private var anchorY = 0; private var anchorZ = 0
    private val groups = LinkedHashMap<LightOwner, Group>()
    private val groupPool = ArrayList<Group>()
    private var poolUsed = 0
    private val meshes = ArrayList<IntArray>()
    private val quads = EmissiveQuads()

    fun collect(anchor: BlockPos, block: EmitterCollector.() -> Unit): SectionEmitters {
        anchorX = anchor.x; anchorY = anchor.y; anchorZ = anchor.z
        groups.clear(); poolUsed = 0; meshes.clear()
        block()
        return finish()
    }

    fun add(mesh: MeshBucket, feature: Boolean, ownerByOrdinal: ((Int) -> LightOwner?)? = null) {
        fun range(firstTriangle: Int, firstRecord: Int, count: Int, shared: Boolean) = addRange(
            mesh.vertices, mesh.records, firstTriangle * 9, firstRecord * TriangleRecord.INTS, count, shared, feature, ownerByOrdinal,
        )

        val opaqueLoose = mesh.opaqueTriCount - mesh.opaqueQuadCount * 2
        val opaqueRecords = mesh.opaqueQuadCount + opaqueLoose
        range(0, 0, mesh.opaqueQuadCount, shared = true)
        range(mesh.opaqueQuadCount * 2, mesh.opaqueQuadCount, opaqueLoose, shared = false)
        range(mesh.opaqueTriCount, opaqueRecords, mesh.nonOpaqueQuadCount, shared = true)
        range(
            mesh.opaqueTriCount + mesh.nonOpaqueQuadCount * 2, opaqueRecords + mesh.nonOpaqueQuadCount,
            mesh.nonOpaqueTriCount - mesh.nonOpaqueQuadCount * 2, shared = false,
        )
    }

    fun addRange(
        vertices: FloatArray, records: IntArray, vertStart: Int, recStart: Int, count: Int,
        shared: Boolean, feature: Boolean, ownerByOrdinal: ((Int) -> LightOwner?)?,
    ) {
        if (count == 0) return
        val meshIndex = meshes.size
        meshes += records
        val vertStride = if (shared) 18 else 9
        val cornerCount = if (shared) 6 else 3
        for (i in 0..<count) {
            val rec = recStart + i * TriangleRecord.INTS
            val emWord = records[rec + TriangleRecord.EMISSION_WORD]
            val emHalf = emWord and 0xFFFF
            val named = emWord ushr 16
            if (named != 0) records[rec + TriangleRecord.EMISSION_WORD] = emHalf
            if (emHalf == 0 || emHalf >= 0x7C00 || (ownerByOrdinal != null && named == 0)) continue
            val em = java.lang.Float.float16ToFloat(emHalf.toShort())
            val flags = TriangleRecord.flags(records, rec)
            val material = if (feature) TriangleRecord.featureMaterialFlags(flags) else 0
            val tint = TriangleRecord.tint(records, rec)
            val cutout = flags and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT
            val vScale = if (material and TerrainLayout.REPEAT_V_FLAG != 0) TerrainLayout.REPEAT_V_SCALE else 1f
            val vBase = vertStart + i * vertStride
            for (c in 0..<cornerCount) quads.recordCorner(
                c, vertices, vBase + c * 3, TriangleRecord.packedUv(records, rec, c % 3, c >= 3), vScale,
            )
            quads.clear()
            val texture = if (feature) featureEmitterTexInfo(flags) else EmissiveQuads.TERRAIN_TEX
            if (shared) quads.pair(em, tint, texture, cutout) else quads.lone(em, tint, texture, cutout)
            if (quads.count == 0) continue

            val baseOwner = if (ownerByOrdinal != null) ownerByOrdinal(named) ?: continue else null
            val group = if (baseOwner != null && material and TerrainLayout.REPEAT_V_FLAG == 0) {
                groups[baseOwner] ?: allocGroup(baseOwner, blockCoord(0, false), blockCoord(1, false), blockCoord(2, false))
            } else {
                val clamped = baseOwner == null
                val bx = blockCoord(0, clamped); val by = blockCoord(1, clamped); val bz = blockCoord(2, clamped)
                val owner = if (baseOwner == null) LightOwner(LightOwner.Kind.BLOCK, BlockPos.asLong(bx, by, bz))
                else baseOwner.copy(part = SectionPos.blockToSectionCoord(by))
                groups[owner] ?: allocGroup(owner, bx, by, bz)
            }
            group.append(quads, (anchorX - group.bx).toFloat(), (anchorY - group.by).toFloat(), (anchorZ - group.bz).toFloat())
            group.stampMesh.add(meshIndex); group.stampRec.add(rec)
        }
    }

    private fun blockCoord(axis: Int, clamped: Boolean): Int {
        val f = quads.floats
        val nx = f[4] * f[8] - f[5] * f[7]; val ny = f[5] * f[6] - f[3] * f[8]; val nz = f[3] * f[7] - f[4] * f[6]
        val invLen = 1f / sqrt(nx * nx + ny * ny + nz * nz)
        val s = if (quads.ints[EmitterFaces.FLAGS] and EmissiveQuads.LONE != 0) 1f / 3f else 0.5f
        val normal = when (axis) { 0 -> nx; 1 -> ny; else -> nz }
        val anchor = when (axis) { 0 -> anchorX; 1 -> anchorY; else -> anchorZ }
        val coord = anchor + floor(f[axis] + (f[3 + axis] + f[6 + axis]) * s - normal * invLen * (1f / 32f)).toInt()
        if (!clamped) return coord
        val low = anchor and -SectionPos.SECTION_SIZE
        return coord.coerceIn(low, low + SectionPos.SECTION_SIZE - 1)
    }

    private fun allocGroup(owner: LightOwner, bx: Int, by: Int, bz: Int): Group {
        val group = if (poolUsed < groupPool.size) groupPool[poolUsed] else Group().also { groupPool += it }
        poolUsed++
        group.reset(bx, by, bz); groups[owner] = group
        return group
    }

    private fun finish(): SectionEmitters {
        if (groups.isEmpty()) return SectionEmitters.EMPTY
        val out = ArrayList<SurfaceLight>(groups.size)
        for ((owner, group) in groups) {
            val ordinal = out.size + 1
            for (k in 0..<group.stampRec.size) TriangleRecord.setEmitterOrdinal(meshes[group.stampMesh.getInt(k)], group.stampRec.getInt(k), ordinal)
            val fl = group.floats.copyOf(group.count * EmitterFaces.FLOAT_STRIDE)
            val il = group.ints.copyOf(group.count * EmitterFaces.INT_STRIDE)
            out += SurfaceLight(owner, BlockPos(group.bx, group.by, group.bz), EmitterFaces(group.count, fl, il))
        }
        return SectionEmitters(out)
    }
}

/** Each put returns where the scene finds the numbers of these lights, or 0 when there are none. */
interface LightSink {
    fun putTerrainSection(key: Long, emitters: SectionEmitters): Int
    fun removeTerrainSection(key: Long)
    fun clearTerrain()
    fun putFeatureSection(key: Long, emitters: SectionEmitters): Int
    fun removeFeatureSection(key: Long)
    fun putEntitySection(key: Long, emitters: SectionEmitters): Int
    fun removeEntitySection(key: Long)
    fun putMoving(emitters: SectionEmitters): Int
    fun clearFeatures()
}

object NoOpLightSink : LightSink {
    override fun putTerrainSection(key: Long, emitters: SectionEmitters) = 0
    override fun removeTerrainSection(key: Long) = Unit
    override fun clearTerrain() = Unit
    override fun putFeatureSection(key: Long, emitters: SectionEmitters) = 0
    override fun removeFeatureSection(key: Long) = Unit
    override fun putEntitySection(key: Long, emitters: SectionEmitters) = 0
    override fun removeEntitySection(key: Long) = Unit
    override fun putMoving(emitters: SectionEmitters) = 0
    override fun clearFeatures() = Unit
}

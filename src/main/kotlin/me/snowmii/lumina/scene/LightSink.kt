package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.features.FeatureShape
import me.snowmii.lumina.scene.features.Placements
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
    private var cachedHash = 0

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
        other is EmitterFaces && count == other.count &&
            floats.contentEquals(other.floats) && ints.contentEquals(other.ints)
        )

    override fun hashCode(): Int {
        var h = cachedHash
        if (h == 0) {
            h = 31 * floats.contentHashCode() + ints.contentHashCode()
            if (h == 0) h = 1
            cachedHash = h
        }
        return h
    }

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
            EmitterCollector().collect(anchor, block = collect)
    }
}

/** Groups glowing triangles into one light per owner and writes each light's place in the list into its triangles. */
internal class EmitterCollector {
    private class Group {
        var bx = 0; var by = 0; var bz = 0; var count = 0
        var floats = FloatArray(4 * EmitterFaces.FLOAT_STRIDE)
        var ints = IntArray(4 * EmitterFaces.INT_STRIDE)
        var minU = Float.POSITIVE_INFINITY; var minV = Float.POSITIVE_INFINITY
        var maxU = Float.NEGATIVE_INFINITY; var maxV = Float.NEGATIVE_INFINITY
        val stampMesh = IntArrayList(4)
        val stampRec = IntArrayList(4)
        val stampPlList = IntArrayList(4)
        val stampPlIdx = IntArrayList(4)

        fun reset(bx: Int, by: Int, bz: Int) {
            this.bx = bx; this.by = by; this.bz = bz; count = 0
            minU = Float.POSITIVE_INFINITY; minV = Float.POSITIVE_INFINITY
            maxU = Float.NEGATIVE_INFINITY; maxV = Float.NEGATIVE_INFINITY
            stampMesh.clear(); stampRec.clear(); stampPlList.clear(); stampPlIdx.clear()
        }

        fun updateUvBounds(u: Float, v: Float, du1: Float, dv1: Float, du2: Float, dv2: Float, lone: Boolean) {
            val far = if (lone) 0f else 1f
            val u0 = u + minOf(0f, du1, du2, far * (du1 + du2))
            val u1 = u + maxOf(0f, du1, du2, far * (du1 + du2))
            val v0 = v + minOf(0f, dv1, dv2, far * (dv1 + dv2))
            val v1 = v + maxOf(0f, dv1, dv2, far * (dv1 + dv2))
            if (u0 < minU) minU = u0; if (u1 > maxU) maxU = u1
            if (v0 < minV) minV = v0; if (v1 > maxV) maxV = v1
        }

        fun canMergeWith(other: Group): Boolean {
            if (count == 0 || other.count == 0) return false
            if (ints[EmitterFaces.TEXTURE] != other.ints[EmitterFaces.TEXTURE]) return false
            if (ints[EmitterFaces.TINT] != other.ints[EmitterFaces.TINT]) return false
            if ((ints[EmitterFaces.FLAGS] and EmissiveQuads.CUTOUT) != (other.ints[EmitterFaces.FLAGS] and EmissiveQuads.CUTOUT)) return false
            if (floats[15].toRawBits() != other.floats[15].toRawBits()) return false
            return minU < other.maxU && other.minU < maxU && minV < other.maxV && other.minV < maxV
        }

        fun appendGroup(other: Group, dx: Float, dy: Float, dz: Float) {
            val add = other.count
            val nf = (count + add) * EmitterFaces.FLOAT_STRIDE
            if (floats.size < nf) floats = floats.copyOf(maxOf(nf, floats.size * 2))
            val ni = (count + add) * EmitterFaces.INT_STRIDE
            if (ints.size < ni) ints = ints.copyOf(maxOf(ni, ints.size * 2))
            val fo = count * EmitterFaces.FLOAT_STRIDE
            other.floats.copyInto(floats, fo, 0, add * EmitterFaces.FLOAT_STRIDE)
            other.ints.copyInto(ints, count * EmitterFaces.INT_STRIDE, 0, add * EmitterFaces.INT_STRIDE)
            if (dx != 0f || dy != 0f || dz != 0f) {
                for (k in 0..<add) {
                    val o = fo + k * EmitterFaces.FLOAT_STRIDE
                    floats[o] += dx; floats[o + 1] += dy; floats[o + 2] += dz
                }
            }
            count += add
            for (k in 0..<other.stampRec.size) {
                stampMesh.add(other.stampMesh.getInt(k))
                stampRec.add(other.stampRec.getInt(k))
            }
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
                val lone = ints[(count + k) * EmitterFaces.INT_STRIDE + EmitterFaces.FLAGS] and EmissiveQuads.LONE != 0
                updateUvBounds(floats[o + 9], floats[o + 10], floats[o + 11], floats[o + 12], floats[o + 13], floats[o + 14], lone)
            }
            count += add
        }

        fun appendFace(
            ox: Float, oy: Float, oz: Float,
            e1x: Float, e1y: Float, e1z: Float,
            e2x: Float, e2y: Float, e2z: Float,
            u: Float, v: Float, du1: Float, dv1: Float, du2: Float, dv2: Float,
            level: Float, tint: Int, texInfo: Int, flags: Int,
        ) {
            val nf = (count + 1) * EmitterFaces.FLOAT_STRIDE
            if (floats.size < nf) floats = floats.copyOf(maxOf(nf, floats.size * 2))
            val ni = (count + 1) * EmitterFaces.INT_STRIDE
            if (ints.size < ni) ints = ints.copyOf(maxOf(ni, ints.size * 2))
            val fo = count * EmitterFaces.FLOAT_STRIDE
            floats[fo] = ox; floats[fo + 1] = oy; floats[fo + 2] = oz
            floats[fo + 3] = e1x; floats[fo + 4] = e1y; floats[fo + 5] = e1z
            floats[fo + 6] = e2x; floats[fo + 7] = e2y; floats[fo + 8] = e2z
            floats[fo + 9] = u; floats[fo + 10] = v
            floats[fo + 11] = du1; floats[fo + 12] = dv1; floats[fo + 13] = du2; floats[fo + 14] = dv2
            floats[fo + 15] = level
            val io = count * EmitterFaces.INT_STRIDE
            ints[io] = tint; ints[io + 1] = texInfo; ints[io + 2] = flags
            count++
        }

        fun matches(light: SurfaceLight): Boolean {
            if (count != light.faces.count || bx != light.origin.x || by != light.origin.y || bz != light.origin.z) return false
            return java.util.Arrays.equals(floats, 0, count * EmitterFaces.FLOAT_STRIDE, light.faces.floats, 0, count * EmitterFaces.FLOAT_STRIDE) &&
                java.util.Arrays.equals(ints, 0, count * EmitterFaces.INT_STRIDE, light.faces.ints, 0, count * EmitterFaces.INT_STRIDE)
        }
    }

    private var anchorX = 0; private var anchorY = 0; private var anchorZ = 0
    private var hasTerrainBlocks = false
    private val groups = LinkedHashMap<LightOwner, Group>()
    private val prevByOwner = HashMap<LightOwner, SurfaceLight>()
    private val groupPool = ArrayList<Group>()
    private var poolUsed = 0
    private val meshes = ArrayList<IntArray>()
    private val placementLists = ArrayList<Placements>()
    private val quads = EmissiveQuads()
    private val sectionGrid = IntArray(4096)
    private val gridTouched = IntArray(4096)
    private val bfsQueue = IntArray(4096)
    private val componentList = IntArray(4096)
    private val terrainOwners = ArrayList<LightOwner>()
    private val terrainGroups = ArrayList<Group>()

    fun collect(
        anchor: BlockPos, previous: List<SurfaceLight> = emptyList(), block: EmitterCollector.() -> Unit,
    ): SectionEmitters {
        anchorX = anchor.x; anchorY = anchor.y; anchorZ = anchor.z
        hasTerrainBlocks = false
        groups.clear(); prevByOwner.clear(); poolUsed = 0; meshes.clear(); placementLists.clear()
        if (previous.isNotEmpty()) {
            for (i in previous.indices) {
                val light = previous[i]
                prevByOwner[light.owner] = light
            }
        }
        block()
        val result = finish()
        prevByOwner.clear()
        return result
    }

    fun addPlacements(placements: Placements, ownerByOrdinal: (Int) -> LightOwner?) {
        val emissive = placements.emissive
        val count = emissive.size
        if (count == 0) return
        val plListIndex = placementLists.size
        placementLists += placements
        val w = placements.words
        for (e in 0..<count) {
            val i = emissive.getInt(e)
            val base = i * Placements.WORDS
            val emWord = w[base + 14]
            val emHalf = emWord and 0xFFFF
            val named = emWord ushr 16
            if (named != 0) w[base + 14] = emHalf
            if (emHalf == 0 || emHalf >= 0x7C00 || named == 0) continue
            val baseOwner = ownerByOrdinal(named) ?: continue
            val local = placements.shapes[i].localEmitters()
            if (local.count == 0) continue
            val em = java.lang.Float.float16ToFloat(emHalf.toShort())
            val flags = w[base + 12]
            val tint = w[base + 13]
            val cutout = flags and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT
            val texture = featureEmitterTexInfo(flags)
            val m00 = Float.fromBits(w[base]); val m01 = Float.fromBits(w[base + 1]); val m02 = Float.fromBits(w[base + 2]); val tx = Float.fromBits(w[base + 3])
            val m10 = Float.fromBits(w[base + 4]); val m11 = Float.fromBits(w[base + 5]); val m12 = Float.fromBits(w[base + 6]); val ty = Float.fromBits(w[base + 7])
            val m20 = Float.fromBits(w[base + 8]); val m21 = Float.fromBits(w[base + 9]); val m22 = Float.fromBits(w[base + 10]); val tz = Float.fromBits(w[base + 11])
            val lift = Float.fromBits(w[base + 15])
            val lf = local.floats
            val lLone = local.lone
            val lTiles = local.tiles
            var group = groups[baseOwner]
            var appended = false
            for (f in 0..<local.count) {
                val fo = f * FeatureShape.LOCAL_STRIDE
                val lox = lf[fo]; val loy = lf[fo + 1]; val loz = lf[fo + 2]
                val le1x = lf[fo + 3]; val le1y = lf[fo + 4]; val le1z = lf[fo + 5]
                val le2x = lf[fo + 6]; val le2y = lf[fo + 7]; val le2z = lf[fo + 8]
                val e1x = m00 * le1x + m01 * le1y + m02 * le1z
                val e1y = m10 * le1x + m11 * le1y + m12 * le1z
                val e1z = m20 * le1x + m21 * le1y + m22 * le1z
                val e2x = m00 * le2x + m01 * le2y + m02 * le2z
                val e2y = m10 * le2x + m11 * le2y + m12 * le2z
                val e2z = m20 * le2x + m21 * le2y + m22 * le2z
                val nx = e1y * e2z - e1z * e2y
                val ny = e1z * e2x - e1x * e2z
                val nz = e1x * e2y - e1y * e2x
                val area = sqrt(nx * nx + ny * ny + nz * nz)
                if (!(area > 0f) || !area.isFinite()) continue
                val invLen = 1f / area
                val ox = m00 * lox + m01 * loy + m02 * loz + tx + nx * invLen * lift
                val oy = m10 * lox + m11 * loy + m12 * loz + ty + ny * invLen * lift
                val oz = m20 * lox + m21 * loy + m22 * loz + tz + nz * invLen * lift
                val isLone = lLone[f]
                val g = group ?: run {
                    val s = if (isLone) 1f / 3f else 0.5f
                    val bx = anchorX + floor(ox + (e1x + e2x) * s - nx * invLen * FACE_PROBE).toInt()
                    val by = anchorY + floor(oy + (e1y + e2y) * s - ny * invLen * FACE_PROBE).toInt()
                    val bz = anchorZ + floor(oz + (e1z + e2z) * s - nz * invLen * FACE_PROBE).toInt()
                    allocGroup(baseOwner, bx, by, bz).also { group = it }
                }
                val qFlags = (if (cutout) EmissiveQuads.CUTOUT else 0) or
                    (if (isLone) EmissiveQuads.LONE else 0) or
                    (lTiles[f] - 1 shl EmissiveQuads.TILES_SHIFT)
                g.appendFace(
                    ox + (anchorX - g.bx).toFloat(), oy + (anchorY - g.by).toFloat(), oz + (anchorZ - g.bz).toFloat(),
                    e1x, e1y, e1z, e2x, e2y, e2z,
                    lf[fo + 9], lf[fo + 10], lf[fo + 11], lf[fo + 12], lf[fo + 13], lf[fo + 14],
                    em, tint, texture, qFlags,
                )
                appended = true
            }
            if (appended) {
                val g = checkNotNull(group)
                g.stampPlList.add(plListIndex); g.stampPlIdx.add(i)
            }
        }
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

    fun addIndices(
        vertices: FloatArray, records: IntArray, indices: IntArrayList,
        shared: Boolean, feature: Boolean, ownerByOrdinal: ((Int) -> LightOwner?)?,
    ) {
        val count = indices.size
        if (count == 0) return
        val meshIndex = meshes.size
        meshes += records
        val vertStride = if (shared) 18 else 9
        val cornerCount = if (shared) 6 else 3
        for (e in 0..<count) {
            val i = indices.getInt(e)
            addRecord(vertices, records, meshIndex, i * vertStride, i * TriangleRecord.INTS, cornerCount, shared, feature, ownerByOrdinal)
        }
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
            addRecord(
                vertices, records, meshIndex, vertStart + i * vertStride, recStart + i * TriangleRecord.INTS,
                cornerCount, shared, feature, ownerByOrdinal,
            )
        }
    }

    private fun addRecord(
        vertices: FloatArray, records: IntArray, meshIndex: Int, vBase: Int, rec: Int,
        cornerCount: Int, shared: Boolean, feature: Boolean, ownerByOrdinal: ((Int) -> LightOwner?)?,
    ) {
        val emWord = records[rec + TriangleRecord.EMISSION_WORD]
        val emHalf = emWord and 0xFFFF
        val named = emWord ushr 16
        if (named != 0) records[rec + TriangleRecord.EMISSION_WORD] = emHalf
        if (emHalf == 0 || emHalf >= 0x7C00 || (ownerByOrdinal != null && named == 0)) return
        val em = java.lang.Float.float16ToFloat(emHalf.toShort())
        val flags = TriangleRecord.flags(records, rec)
        val material = if (feature) TriangleRecord.featureMaterialFlags(flags) else 0
        val tint = TriangleRecord.tint(records, rec)
        val cutout = flags and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT
        val vScale = if (material and TerrainLayout.REPEAT_V_FLAG != 0) TerrainLayout.REPEAT_V_SCALE else 1f
        for (c in 0..<cornerCount) quads.recordCorner(
            c, vertices, vBase + c * 3, TriangleRecord.packedUv(records, rec, c % 3, c >= 3), vScale,
        )
        quads.clear()
        val texture = if (feature) featureEmitterTexInfo(flags) else EmissiveQuads.TERRAIN_TEX
        if (shared) quads.pair(em, tint, texture, cutout) else quads.lone(em, tint, texture, cutout)
        if (quads.count == 0) return

        val baseOwner = if (ownerByOrdinal != null) ownerByOrdinal(named) ?: return else null
        val group = if (baseOwner != null && material and TerrainLayout.REPEAT_V_FLAG == 0) {
            groups[baseOwner] ?: allocGroup(baseOwner, blockCoord(0, false), blockCoord(1, false), blockCoord(2, false))
        } else {
            val clamped = baseOwner == null
            val bx = blockCoord(0, clamped); val by = blockCoord(1, clamped); val bz = blockCoord(2, clamped)
            val owner = if (baseOwner == null) {
                hasTerrainBlocks = true
                LightOwner(LightOwner.Kind.BLOCK, BlockPos.asLong(bx, by, bz))
            } else baseOwner.copy(part = SectionPos.blockToSectionCoord(by))
            groups[owner] ?: allocGroup(owner, bx, by, bz)
        }
        group.append(quads, (anchorX - group.bx).toFloat(), (anchorY - group.by).toFloat(), (anchorZ - group.bz).toFloat())
        group.stampMesh.add(meshIndex); group.stampRec.add(rec)
    }

    private fun blockCoord(axis: Int, clamped: Boolean): Int {
        val f = quads.floats
        val nx = f[4] * f[8] - f[5] * f[7]; val ny = f[5] * f[6] - f[3] * f[8]; val nz = f[3] * f[7] - f[4] * f[6]
        val invLen = 1f / sqrt(nx * nx + ny * ny + nz * nz)
        val s = if (quads.ints[EmitterFaces.FLAGS] and EmissiveQuads.LONE != 0) 1f / 3f else 0.5f
        val normal = when (axis) { 0 -> nx; 1 -> ny; else -> nz }
        val anchor = when (axis) { 0 -> anchorX; 1 -> anchorY; else -> anchorZ }
        val coord = anchor + floor(f[axis] + (f[3 + axis] + f[6 + axis]) * s - normal * invLen * FACE_PROBE).toInt()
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
        if (hasTerrainBlocks && groups.size > 1) return finishMergedTerrain()
        val out = ArrayList<SurfaceLight>(groups.size)
        for ((owner, group) in groups) emitLight(owner, group, out)
        return SectionEmitters(out)
    }

    private fun emitLight(owner: LightOwner, group: Group, out: MutableList<SurfaceLight>) {
        val ordinal = out.size + 1
        for (k in 0..<group.stampRec.size) TriangleRecord.setEmitterOrdinal(meshes[group.stampMesh.getInt(k)], group.stampRec.getInt(k), ordinal)
        for (k in 0..<group.stampPlIdx.size) placementLists[group.stampPlList.getInt(k)].setEmitterOrdinal(group.stampPlIdx.getInt(k), ordinal)
        val prev = prevByOwner[owner]
        if (prev != null && group.matches(prev)) {
            out += prev
            return
        }
        val fl = group.floats.copyOf(group.count * EmitterFaces.FLOAT_STRIDE)
        val il = group.ints.copyOf(group.count * EmitterFaces.INT_STRIDE)
        out += SurfaceLight(owner, BlockPos(group.bx, group.by, group.bz), EmitterFaces(group.count, fl, il))
    }

    private fun finishMergedTerrain(): SectionEmitters {
        val baseX = anchorX and -SectionPos.SECTION_SIZE
        val baseY = anchorY and -SectionPos.SECTION_SIZE
        val baseZ = anchorZ and -SectionPos.SECTION_SIZE
        terrainOwners.clear(); terrainGroups.clear()
        val out = ArrayList<SurfaceLight>()
        var touchedCount = 0
        for ((owner, group) in groups) {
            val lx = group.bx - baseX; val ly = group.by - baseY; val lz = group.bz - baseZ
            if (owner.kind == LightOwner.Kind.BLOCK && owner.part == 0 && lx in 0..15 && ly in 0..15 && lz in 0..15) {
                val cell = (ly shl 8) or (lz shl 4) or lx
                val idx = terrainGroups.size
                terrainOwners.add(owner); terrainGroups.add(group)
                sectionGrid[cell] = idx + 1
                gridTouched[touchedCount++] = cell
            } else {
                emitLight(owner, group, out)
            }
        }
        for (t in 0..<touchedCount) {
            val startCell = gridTouched[t]
            val startEntry = sectionGrid[startCell]
            if (startEntry == 0) continue
            val seedIdx = startEntry - 1
            val seedGroup = terrainGroups[seedIdx]
            sectionGrid[startCell] = 0
            var qHead = 0; var qTail = 0; var compSize = 0
            bfsQueue[qTail++] = startCell
            componentList[compSize++] = seedIdx
            var totalQuads = seedGroup.count
            var minPosIdx = seedIdx
            while (qHead < qTail) {
                val cell = bfsQueue[qHead++]
                val lx = cell and 15; val lz = (cell ushr 4) and 15; val ly = cell ushr 8
                for (dir in 0..<6) {
                    val nx = lx + DX[dir]; val ny = ly + DY[dir]; val nz = lz + DZ[dir]
                    if ((nx or ny or nz) and 15.inv() != 0) continue
                    val nCell = (ny shl 8) or (nz shl 4) or nx
                    val nEntry = sectionGrid[nCell]
                    if (nEntry == 0) continue
                    val nIdx = nEntry - 1
                    val ng = terrainGroups[nIdx]
                    if (totalQuads + ng.count > MAX_MERGED_QUADS || !seedGroup.canMergeWith(ng)) continue
                    sectionGrid[nCell] = 0
                    bfsQueue[qTail++] = nCell
                    componentList[compSize++] = nIdx
                    totalQuads += ng.count
                    val mg = terrainGroups[minPosIdx]
                    if (ng.bx < mg.bx || (ng.bx == mg.bx && (ng.by < mg.by || (ng.by == mg.by && ng.bz < mg.bz)))) {
                        minPosIdx = nIdx
                    }
                }
            }
            if (compSize == 1) {
                emitLight(terrainOwners[seedIdx], seedGroup, out)
            } else {
                val root = terrainGroups[minPosIdx]
                val rx = root.bx; val ry = root.by; val rz = root.bz
                for (c in 0..<compSize) {
                    val idx = componentList[c]
                    if (idx == minPosIdx) continue
                    val g = terrainGroups[idx]
                    root.appendGroup(g, (g.bx - rx).toFloat(), (g.by - ry).toFloat(), (g.bz - rz).toFloat())
                }
                emitLight(terrainOwners[minPosIdx], root, out)
            }
        }
        return SectionEmitters(out)
    }

    private companion object {
        const val MAX_MERGED_QUADS = 256
        val DX = intArrayOf(1, -1, 0, 0, 0, 0)
        val DY = intArrayOf(0, 0, 1, -1, 0, 0)
        val DZ = intArrayOf(0, 0, 0, 0, 1, -1)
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

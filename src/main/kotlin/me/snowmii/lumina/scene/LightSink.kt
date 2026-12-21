package me.snowmii.lumina.scene

import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.math.floor
import kotlin.math.sqrt

internal class EmissiveQuads {
    val faces = ArrayList<EmitterFace>()
    private val p = FloatArray(18)
    private val t = FloatArray(12)

    fun clear() = faces.clear()

    fun recordCorner(index: Int, vertices: FloatArray, base: Int, packedUv: Int, dx: Float = 0f, dy: Float = 0f, dz: Float = 0f) {
        p[index * 3] = vertices[base] + dx
        p[index * 3 + 1] = vertices[base + 1] + dy
        p[index * 3 + 2] = vertices[base + 2] + dz
        t[index * 2] = TriangleRecord.u(packedUv)
        t[index * 2 + 1] = TriangleRecord.v(packedUv)
    }

    fun lone(level: Float, tint: Int, texInfo: Int, cutout: Boolean) = emit(0, 1, 2, true, level, tint, texInfo, cutout)

    fun pair(level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        var own = -1
        for (a in 0..2) {
            if (!same(a, 3) && !same(a, 4) && !same(a, 5)) { own = a; break }
        }
        var other = -1
        if (own >= 0) {
            for (b in 3..5) {
                if (!same(0, b) && !same(1, b) && !same(2, b)) { other = b; break }
            }
        }
        if (own >= 0 && other >= 0) {
            val s1 = (own + 1) % 3
            val s2 = (own + 2) % 3
            val o3 = own * 3; val s13 = s1 * 3; val s23 = s2 * 3; val ot3 = other * 3
            val o2 = own * 2; val s12 = s1 * 2; val s22 = s2 * 2; val ot2 = other * 2
            if (p[ot3] == p[s13] + p[s23] - p[o3] &&
                p[ot3 + 1] == p[s13 + 1] + p[s23 + 1] - p[o3 + 1] &&
                p[ot3 + 2] == p[s13 + 2] + p[s23 + 2] - p[o3 + 2] &&
                t[ot2] == t[s12] + t[s22] - t[o2] &&
                t[ot2 + 1] == t[s12 + 1] + t[s22 + 1] - t[o2 + 1]
            ) {
                emit(own, s1, s2, false, level, tint, texInfo, cutout)
                return
            }
        }
        emit(0, 1, 2, true, level, tint, texInfo, cutout)
        emit(3, 4, 5, true, level, tint, texInfo, cutout)
    }

    private fun same(a: Int, b: Int): Boolean {
        val a3 = a * 3; val b3 = b * 3
        return p[a3] == p[b3] && p[a3 + 1] == p[b3 + 1] && p[a3 + 2] == p[b3 + 2]
    }

    private fun emit(o: Int, s1: Int, s2: Int, lone: Boolean, level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        val o3 = o * 3; val s13 = s1 * 3; val s23 = s2 * 3
        val e1x = p[s13] - p[o3]; val e1y = p[s13 + 1] - p[o3 + 1]; val e1z = p[s13 + 2] - p[o3 + 2]
        val e2x = p[s23] - p[o3]; val e2y = p[s23 + 1] - p[o3 + 1]; val e2z = p[s23 + 2] - p[o3 + 2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val area = sqrt(nx * nx + ny * ny + nz * nz)
        val o2 = o * 2; val s12 = s1 * 2; val s22 = s2 * 2
        val du1 = t[s12] - t[o2]; val dv1 = t[s12 + 1] - t[o2 + 1]
        val du2 = t[s22] - t[o2]; val dv2 = t[s22 + 1] - t[o2 + 1]
        val det = du1 * dv2 - dv1 * du2
        if (!(area > 0f) || !area.isFinite() || det == 0f || !det.isFinite()) return
        faces += EmitterFace(
            Vector3f(p[o3], p[o3 + 1], p[o3 + 2]), Vector3f(e1x, e1y, e1z), Vector3f(e2x, e2y, e2z),
            Vector2f(t[o2], t[o2 + 1]), Vector2f(du1, dv1), Vector2f(du2, dv2),
            level, tint, texInfo, (if (cutout) CUTOUT else 0) or (if (lone) LONE else 0),
        )
    }

    companion object {
        const val LONE = 1 shl 4
        const val CUTOUT = 1 shl 5
        const val GRAYSCALE_TEX = 1 shl 24
        const val PARTICLE_TEX = 1 shl 25
        const val MATERIAL_TEXTURES_TEX = 1 shl 26
        const val BLOCK_ATLAS_MATERIAL_TEX = 1 shl 27
        const val TERRAIN_TEX = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX or BLOCK_ATLAS_MATERIAL_TEX
    }
}

internal fun glowsEmitter(level: Float): Boolean = level > 0f && level.isFinite()

internal fun emitterCutout(records: IntArray, base: Int): Boolean =
    TriangleRecord.flags(records, base) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT

internal fun featureEmitterTexInfo(packedMaterial: Int): Int {
    val texIndex = TriangleRecord.featureTextureIndex(packedMaterial)
    val flags = TriangleRecord.featureMaterialFlags(packedMaterial)
    var info = texIndex
    if (flags and TerrainLayout.GRAYSCALE_TEXTURE_FLAG != 0) info = info or EmissiveQuads.GRAYSCALE_TEX
    if (flags and TerrainLayout.VERTEX_ALPHA_FLAG != 0) info = info or EmissiveQuads.PARTICLE_TEX
    if (flags and TerrainLayout.MATERIAL_TEXTURES_FLAG != 0) {
        info = info or EmissiveQuads.MATERIAL_TEXTURES_TEX
    } else if (texIndex == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX &&
        flags and (TerrainLayout.PARTICLE_FLAG or TerrainLayout.GRAYSCALE_TEXTURE_FLAG) == 0
    ) {
        info = info or EmissiveQuads.BLOCK_ATLAS_MATERIAL_TEX
    }
    return info
}

/** Block models are authored on a 1/16 grid, so half a model pixel pushes a face's centroid into its own block. */
private const val HALF_MODEL_PIXEL = 1f / 32f

data class EmitterFace(
    val origin: Vector3f,
    val e1: Vector3f,
    val e2: Vector3f,
    val uv: Vector2f,
    val uvE1: Vector2f,
    val uvE2: Vector2f,
    val emission: Float,
    val tint: Int,
    val texture: Int,
    val flags: Int,
) {
    val lone: Boolean get() = flags and EmissiveQuads.LONE != 0

    fun block(anchor: BlockPos): BlockPos {
        val normal = e1.cross(e2, Vector3f()).normalize()
        val centroid = Vector3f(e1).add(e2).mul(if (lone) 1f / 3f else 0.5f).add(origin)
            .fma(-HALF_MODEL_PIXEL, normal)
        return anchor.offset(floor(centroid.x).toInt(), floor(centroid.y).toInt(), floor(centroid.z).toInt())
    }

    fun relativeTo(anchor: BlockPos, block: BlockPos): EmitterFace = copy(
        origin = Vector3f(origin).add(
            (anchor.x - block.x).toFloat(), (anchor.y - block.y).toFloat(), (anchor.z - block.z).toFloat(),
        ),
    )
}

data class SurfaceLight(val origin: BlockPos, val quads: List<EmitterFace>) {
    val quadCount: Int get() = quads.size
}

internal class BlockFaces(private val anchor: BlockPos) {
    class Group {
        val faces = ArrayList<EmitterFace>()
        val stamps = ArrayList<(Int) -> Unit>()
    }

    val groups = LinkedHashMap<BlockPos, Group>()

    fun add(faces: List<EmitterFace>, stamp: (Int) -> Unit) {
        val block = faces.firstOrNull()?.block(anchor) ?: return
        val group = groups.getOrPut(block) { Group() }
        group.faces += faces
        group.stamps += stamp
    }

    fun emitters(): SectionEmitters {
        if (groups.isEmpty()) return SectionEmitters.EMPTY
        return SectionEmitters(groups.entries.mapIndexed { index, (block, group) ->
            group.stamps.forEach { it(index + 1) }
            SurfaceLight(block, group.faces.map { it.relativeTo(anchor, block) })
        })
    }
}

class SectionEmitters(val lights: List<SurfaceLight>) {
    companion object {
        val EMPTY = SectionEmitters(emptyList())

        internal fun collect(key: Long, mesh: MeshBucket): SectionEmitters {
            val blocks = BlockFaces(SectionPos.of(key).origin())
            val quads = EmissiveQuads()
            var triangle = 0
            while (triangle < mesh.triangleCount) {
                val first = triangle++
                val record = mesh.recordOffset(first)
                val emission = TriangleRecord.emission(mesh.records, record)
                if (!glowsEmitter(emission)) continue

                val tint = TriangleRecord.tint(mesh.records, record)
                val cutout = emitterCutout(mesh.records, record)
                val paired = isEmitterPair(mesh, triangle, emission, tint, cutout)
                val secondRecord = if (paired) mesh.recordOffset(triangle++) else record
                val shared = paired && mesh.sharedSecond(first + 1)
                val corners = if (paired) 6 else 3
                for (corner in 0 until corners) {
                    val second = corner >= 3
                    val uv = TriangleRecord.packedUv(
                        mesh.records, if (second) secondRecord else record,
                        corner % 3, second && shared,
                    )
                    quads.recordCorner(corner, mesh.vertices, (first * 3 + corner) * 3, uv)
                }
                quads.clear()
                if (paired) quads.pair(emission, tint, EmissiveQuads.TERRAIN_TEX, cutout)
                else quads.lone(emission, tint, EmissiveQuads.TERRAIN_TEX, cutout)
                blocks.add(quads.faces) { ordinal ->
                    TriangleRecord.setEmitterOrdinal(mesh.records, record, ordinal)
                    if (secondRecord != record) TriangleRecord.setEmitterOrdinal(mesh.records, secondRecord, ordinal)
                }
            }
            return blocks.emitters()
        }

        private fun isEmitterPair(
            mesh: MeshBucket, second: Int, emission: Float, tint: Int, cutout: Boolean,
        ): Boolean {
            if (second >= mesh.triangleCount || second == mesh.opaqueTriCount) return false
            if (mesh.flags(second) and TriangleRecord.FLAG_QUAD_SECOND_TRI == 0) return false
            val record = mesh.recordOffset(second)
            return TriangleRecord.emission(mesh.records, record) == emission &&
                TriangleRecord.tint(mesh.records, record) == tint && emitterCutout(mesh.records, record) == cutout
        }
    }
}

interface LightSink {
    fun putTerrainSection(key: Long, emitters: SectionEmitters): Int
    fun removeTerrainSection(key: Long)
    fun clearTerrain()

    fun putFeatureSection(key: Long, emitters: SectionEmitters): Int
    fun removeFeatureSection(key: Long)
    fun clearFeatures()

    fun putDynamicEmitter(ownerKey: Long, origin: BlockPos, faces: List<EmitterFace>): Int
    fun removeDynamicEmitter(ownerKey: Long)
    fun clearDynamic()
}

object NoOpLightSink : LightSink {
    override fun putTerrainSection(key: Long, emitters: SectionEmitters): Int = 0
    override fun removeTerrainSection(key: Long) = Unit
    override fun clearTerrain() = Unit

    override fun putFeatureSection(key: Long, emitters: SectionEmitters): Int = 0
    override fun removeFeatureSection(key: Long) = Unit
    override fun clearFeatures() = Unit

    override fun putDynamicEmitter(ownerKey: Long, origin: BlockPos, faces: List<EmitterFace>): Int = 0
    override fun removeDynamicEmitter(ownerKey: Long) = Unit
    override fun clearDynamic() = Unit
}

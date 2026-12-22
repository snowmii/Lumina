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
    fun recordCorner(i: Int, verts: FloatArray, base: Int, packedUv: Int, dx: Float = 0f, dy: Float = 0f, dz: Float = 0f) {
        p[i * 3] = verts[base] + dx; p[i * 3 + 1] = verts[base + 1] + dy; p[i * 3 + 2] = verts[base + 2] + dz
        t[i * 2] = TriangleRecord.u(packedUv); t[i * 2 + 1] = TriangleRecord.v(packedUv)
    }

    fun lone(level: Float, tint: Int, texInfo: Int, cutout: Boolean) = emit(0, 1, 2, true, level, tint, texInfo, cutout)
    fun pair(level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        val own = (0..2).firstOrNull { a -> (3..5).none { b -> same(a, b) } } ?: -1
        val other = if (own >= 0) (3..5).firstOrNull { b -> (0..2).none { a -> same(a, b) } } ?: -1 else -1
        if (own >= 0 && other >= 0) {
            val s1 = (own + 1) % 3
            val s2 = (own + 2) % 3
            if ((0..2).all { k -> p[other * 3 + k] == p[s1 * 3 + k] + p[s2 * 3 + k] - p[own * 3 + k] } &&
                (0..1).all { k -> t[other * 2 + k] == t[s1 * 2 + k] + t[s2 * 2 + k] - t[own * 2 + k] }
            ) {
                emit(own, s1, s2, false, level, tint, texInfo, cutout); return
            }
        }
        emit(0, 1, 2, true, level, tint, texInfo, cutout); emit(3, 4, 5, true, level, tint, texInfo, cutout)
    }

    private fun same(a: Int, b: Int) = p[a * 3] == p[b * 3] && p[a * 3 + 1] == p[b * 3 + 1] && p[a * 3 + 2] == p[b * 3 + 2]
    private fun emit(o: Int, s1: Int, s2: Int, lone: Boolean, level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        val e1x = p[s1 * 3] - p[o * 3]
        val e1y = p[s1 * 3 + 1] - p[o * 3 + 1]
        val e1z = p[s1 * 3 + 2] - p[o * 3 + 2]
        val e2x = p[s2 * 3] - p[o * 3]
        val e2y = p[s2 * 3 + 1] - p[o * 3 + 1]
        val e2z = p[s2 * 3 + 2] - p[o * 3 + 2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val area = sqrt(nx * nx + ny * ny + nz * nz)
        val du1 = t[s1 * 2] - t[o * 2]
        val dv1 = t[s1 * 2 + 1] - t[o * 2 + 1]
        val du2 = t[s2 * 2] - t[o * 2]
        val dv2 = t[s2 * 2 + 1] - t[o * 2 + 1]
        val det = du1 * dv2 - dv1 * du2
        if (!(area > 0f) || !area.isFinite() || det == 0f || !det.isFinite()) return
        faces += EmitterFace(
            Vector3f(p[o * 3], p[o * 3 + 1], p[o * 3 + 2]), Vector3f(e1x, e1y, e1z), Vector3f(e2x, e2y, e2z),
            Vector2f(t[o * 2], t[o * 2 + 1]), Vector2f(du1, dv1), Vector2f(du2, dv2),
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

data class EmitterFace(
    val origin: Vector3f, val e1: Vector3f, val e2: Vector3f,
    val uv: Vector2f, val uvE1: Vector2f, val uvE2: Vector2f,
    val emission: Float, val tint: Int, val texture: Int, val flags: Int,
) {
    val lone: Boolean get() = flags and EmissiveQuads.LONE != 0
    fun block(anchor: BlockPos): BlockPos {
        val n = e1.cross(e2, Vector3f()).normalize()
        val c = Vector3f(e1).add(e2).mul(if (lone) 1f / 3f else 0.5f).add(origin).fma(-1f / 32f, n)
        return anchor.offset(floor(c.x).toInt(), floor(c.y).toInt(), floor(c.z).toInt())
    }

    fun relativeTo(anchor: BlockPos, block: BlockPos): EmitterFace = copy(
        origin = Vector3f(origin).add(
            (anchor.x - block.x).toFloat(),
            (anchor.y - block.y).toFloat(),
            (anchor.z - block.z).toFloat(),
        ),
    )
}

data class SurfaceLight(val origin: BlockPos, val quads: List<EmitterFace>) {
    val quadCount: Int get() = quads.size
}

class SectionEmitters(val lights: List<SurfaceLight>) {
    companion object {
        val EMPTY = SectionEmitters(emptyList())
        internal fun collect(key: Long, mesh: MeshBucket, feature: Boolean = false): SectionEmitters {
            val collector = EmitterCollector(SectionPos.of(key).origin(), feature)
            collector.add(mesh)
            return SectionEmitters(collector.finish { index, _ -> index + 1 })
        }
    }
}

/** Groups glowing triangles into one light per block and writes each light's number into its triangles. */
internal class EmitterCollector(private val anchor: BlockPos, private val feature: Boolean) {
    private class Group {
        val faces = ArrayList<EmitterFace>()
        val stamps = ArrayList<(Int) -> Unit>()
    }

    private val groups = LinkedHashMap<BlockPos, Group>()
    private val quads = EmissiveQuads()

    fun add(mesh: MeshBucket) {
        val records = mesh.records
        var tri = 0
        while (tri < mesh.triangleCount) {
            val first = tri++
            val rec = mesh.recordOffset(first)
            val flags = TriangleRecord.flags(records, rec)
            val em = TriangleRecord.emission(records, rec)
            if (!glowsEmitter(em) || feature && TriangleRecord.featureMaterialFlags(flags) and TerrainLayout.DIRECT_RADIANCE_FLAG != 0) {
                if (mesh.sharedSecond(tri)) tri++
                continue
            }
            val tint = TriangleRecord.tint(records, rec)
            val cutout = emitterCutout(records, rec)
            val shared = tri < mesh.triangleCount && mesh.sharedSecond(tri)
            for (c in 0..<(if (shared) 6 else 3)) quads.recordCorner(
                c, mesh.vertices, (first * 3 + c) * 3, TriangleRecord.packedUv(records, rec, c % 3, c >= 3),
            )
            if (shared) tri++
            quads.clear()
            val texture = if (feature) featureEmitterTexInfo(flags) else EmissiveQuads.TERRAIN_TEX
            if (shared) quads.pair(em, tint, texture, cutout) else quads.lone(em, tint, texture, cutout)
            val group = groups.getOrPut(quads.faces.firstOrNull()?.block(anchor) ?: continue, ::Group)
            group.faces += quads.faces
            group.stamps += { TriangleRecord.setEmitterOrdinal(records, rec, it) }
        }
    }

    fun finish(numberOf: (index: Int, light: SurfaceLight) -> Int): List<SurfaceLight> = groups.entries.mapIndexed { i, (block, group) ->
        SurfaceLight(block, group.faces.map { it.relativeTo(anchor, block) }).also { light ->
            val number = numberOf(i, light)
            group.stamps.forEach { it(number) }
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
    override fun putTerrainSection(key: Long, emitters: SectionEmitters) = 0
    override fun removeTerrainSection(key: Long) = Unit
    override fun clearTerrain() = Unit
    override fun putFeatureSection(key: Long, emitters: SectionEmitters) = 0
    override fun removeFeatureSection(key: Long) = Unit
    override fun clearFeatures() = Unit
    override fun putDynamicEmitter(ownerKey: Long, origin: BlockPos, faces: List<EmitterFace>) = 0
    override fun removeDynamicEmitter(ownerKey: Long) = Unit
    override fun clearDynamic() = Unit
}

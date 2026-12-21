package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissiveSprites
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.client.resources.model.geometry.ItemQuads
import org.joml.Matrix4fc

/** Local-space quads (4 corner positions and packed UVs each) that the GPU poses into an object's triangles. */
internal class FeatureShape private constructor(val faces: IntArray) {
    val id = nextId++
    val faceCount = faces.size / FACE_WORDS
    val triangleCount = faceCount * TRIANGLES_PER_QUAD

    private class Builder(faceCount: Int) {
        val words = IntArray(faceCount * FACE_WORDS)

        fun put(face: Int, corner: Int, x: Float, y: Float, z: Float, u: Float, v: Float): Boolean {
            if (!(x + y + z + u + v).isFinite()) return false
            val base = face * FACE_WORDS
            words[base + corner * POSITION_COMPONENTS] = x.toRawBits()
            words[base + corner * POSITION_COMPONENTS + 1] = y.toRawBits()
            words[base + corner * POSITION_COMPONENTS + 2] = z.toRawBits()
            words[base + POSITION_WORDS + corner] = TriangleRecord.packUv(u.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
            return true
        }

        fun isShareable(face: Int): Boolean {
            val uvBase = face * FACE_WORDS + POSITION_WORDS
            return (words[uvBase] xor words[uvBase + 1] xor words[uvBase + 2]) == words[uvBase + 3]
        }
    }

    companion object {
        private var nextId = 1
        private const val POSITION_WORDS = QUAD_CORNERS * POSITION_COMPONENTS
        const val FACE_WORDS = POSITION_WORDS + QUAD_CORNERS

        fun of(cube: ModelPart.Cube, mapping: UvMapping?): FeatureShape? {
            val polygons = cube.polygons
            if (polygons.isEmpty()) return null
            val shape = Builder(polygons.size)
            for ((face, polygon) in polygons.withIndex()) {
                val vertices = polygon.vertices()
                if (vertices.size != QUAD_CORNERS) return null
                for ((corner, vertex) in vertices.withIndex()) {
                    val u = mapping?.getU(vertex.u()) ?: vertex.u()
                    val v = mapping?.getV(vertex.v()) ?: vertex.v()
                    if (!shape.put(face, corner, vertex.worldX(), vertex.worldY(), vertex.worldZ(), u, v)) return null
                }
                if (!shape.isShareable(face)) return null
            }
            return FeatureShape(shape.words)
        }

        fun of(quads: List<BakedQuad>): FeatureShape? {
            val shape = Builder(quads.size)
            for ((face, quad) in quads.withIndex()) {
                for (corner in 0..<QUAD_CORNERS) {
                    val p = quad.position(corner)
                    val uv = quad.packedUV(corner)
                    if (!shape.put(face, corner, p.x(), p.y(), p.z(), UVPair.unpackU(uv), UVPair.unpackV(uv))) return null
                }
                if (!shape.isShareable(face)) return null
            }
            return FeatureShape(shape.words)
        }
    }
}

/** The quads of one item model that share a render type, tint layer and sprite emission. */
internal class ItemShapeGroup(
    private val none: RenderType, private val glint: RenderType, private val special: RenderType,
    val tintIndex: Int, val radiance: Float, val shape: FeatureShape,
) {
    fun renderType(foil: ItemStackRenderState.FoilType): RenderType = when (foil) {
        ItemStackRenderState.FoilType.NONE -> none
        ItemStackRenderState.FoilType.STANDARD -> glint
        ItemStackRenderState.FoilType.SPECIAL -> special
    }
}

/** Shapes keyed by the vanilla model objects they come from; a resource reload makes new keys. */
internal object FeatureShapes {
    var generation = 0; private set
    private val cubes = Reference2ObjectOpenHashMap<ModelPart.Cube, Reference2ObjectOpenHashMap<UvMapping?, FeatureShape?>>()
    private val items = Reference2ObjectOpenHashMap<ItemQuads, List<ItemShapeGroup>?>()

    fun clear() { cubes.clear(); items.clear(); generation++ }

    /** Posed triangles never become NEE lights, so only materials that emit nothing or only direct radiance pose. */
    fun posesAs(material: FeatureMaterial, emission: Float): Boolean =
        material.flags and TerrainLayout.PARTICLE_FLAG == 0 && (emission == 0f || material.directRadiance)

    fun isAffine(m: Matrix4fc): Boolean =
        m.properties() and Matrix4fc.PROPERTY_AFFINE.toInt() != 0 &&
            (m.m00() + m.m10() + m.m20() + m.m30() + m.m01() + m.m11() + m.m21() + m.m31() +
                m.m02() + m.m12() + m.m22() + m.m32()).isFinite()

    fun cube(cube: ModelPart.Cube, mapping: UvMapping?): FeatureShape? {
        val byMapping = cubes.computeIfAbsent(cube) { Reference2ObjectOpenHashMap(1) }
        if (byMapping.containsKey(mapping)) return byMapping[mapping]
        return FeatureShape.of(cube, mapping).also { byMapping[mapping] = it }
    }

    fun item(quads: ItemQuads): List<ItemShapeGroup>? {
        if (items.containsKey(quads)) return items[quads]
        return groupItem(quads).also { items[quads] = it }
    }

    private data class ItemKey(val none: RenderType, val glint: RenderType, val special: RenderType, val tint: Int, val radiance: Float)

    private fun groupItem(itemQuads: ItemQuads): List<ItemShapeGroup>? {
        val byKey = LinkedHashMap<ItemKey, ArrayList<BakedQuad>>(2)
        for (quad in itemQuads.all()) {
            val info = quad.materialInfo()
            val radiance = Emission.bakedQuadRadiance(quad, EmissiveSprites.exclusiveSpriteEmission(info.sprite()))
            val key = ItemKey(
                info.itemRenderType(), info.itemGlintRenderType(), info.itemGlintSpecialRenderType(),
                if (info.isTinted) info.tintIndex() else -1, radiance,
            )
            byKey.getOrPut(key, ::ArrayList) += quad
        }
        return byKey.map { (key, quads) ->
            ItemShapeGroup(key.none, key.glint, key.special, key.tint, key.radiance, FeatureShape.of(quads) ?: return null)
        }
    }
}

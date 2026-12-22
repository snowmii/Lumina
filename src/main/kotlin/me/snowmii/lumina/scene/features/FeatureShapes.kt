package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissiveSprites
import me.snowmii.lumina.scene.TriangleRecord
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.client.resources.model.geometry.ItemQuads

/** Local-space quads the GPU poses: per face 4 corner positions, then 4 packed UVs. */
internal class FeatureShape private constructor(val words: IntArray) {
    val faceCount: Int get() = words.size / FACE_WORDS

    companion object {
        private const val CORNERS = 4
        private const val POSITION_WORDS = CORNERS * 3
        const val FACE_WORDS = POSITION_WORDS + CORNERS

        /** Null when a face cannot share one triangle record between its two halves. */
        fun of(faceCount: Int, corner: (face: Int, corner: Int, put: (Float, Float, Float, Float, Float) -> Unit) -> Unit): FeatureShape? {
            val words = IntArray(faceCount * FACE_WORDS)
            for (face in 0..<faceCount) {
                val base = face * FACE_WORDS
                for (c in 0..<CORNERS) corner(face, c) { x, y, z, u, v ->
                    words[base + c * 3] = x.toRawBits()
                    words[base + c * 3 + 1] = y.toRawBits()
                    words[base + c * 3 + 2] = z.toRawBits()
                    words[base + POSITION_WORDS + c] = TriangleRecord.packUv(u.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
                }
                val uv = base + POSITION_WORDS
                if (words[uv] xor words[uv + 1] xor words[uv + 2] != words[uv + 3]) return null
            }
            return FeatureShape(words)
        }
    }
}

/** The quads of one item model that share a render type, tint layer and glow. */
internal class ItemShape(
    private val plain: RenderType, private val glint: RenderType, private val specialGlint: RenderType,
    val tintIndex: Int, val radiance: Float, val shape: FeatureShape,
) {
    fun renderType(foil: ItemStackRenderState.FoilType): RenderType = when (foil) {
        ItemStackRenderState.FoilType.NONE -> plain
        ItemStackRenderState.FoilType.STANDARD -> glint
        ItemStackRenderState.FoilType.SPECIAL -> specialGlint
    }
}

/** Shapes keyed by the vanilla model objects they come from; a resource reload makes new objects. */
internal class FeatureShapes {
    private val cubes = Reference2ObjectOpenHashMap<ModelPart.Cube, Reference2ObjectOpenHashMap<UvMapping?, FeatureShape?>>()
    private val items = Reference2ObjectOpenHashMap<ItemQuads, List<ItemShape>?>()

    fun clear() {
        cubes.clear(); items.clear()
    }

    fun cube(cube: ModelPart.Cube, mapping: UvMapping?): FeatureShape? {
        val byMapping = cubes.getOrPut(cube) { Reference2ObjectOpenHashMap(1) }
        if (byMapping.containsKey(mapping)) return byMapping[mapping]
        val faces = cube.polygons
        val shape = if (cube.javaClass != ModelPart.Cube::class.java || faces.any { it.vertices().size != 4 }) null
        else FeatureShape.of(faces.size) { face, corner, put ->
            val v = faces[face].vertices()[corner]
            put(v.worldX(), v.worldY(), v.worldZ(), mapping?.getU(v.u()) ?: v.u(), mapping?.getV(v.v()) ?: v.v())
        }
        byMapping[mapping] = shape
        return shape
    }

    fun item(quads: ItemQuads): List<ItemShape>? {
        if (!items.containsKey(quads)) items[quads] = group(quads)
        return items[quads]
    }

    private data class ItemKey(
        val plain: RenderType, val glint: RenderType, val special: RenderType, val tint: Int, val radiance: Float,
    )

    private fun group(itemQuads: ItemQuads): List<ItemShape>? = itemQuads.all().groupBy { quad ->
        val info = quad.materialInfo()
        ItemKey(
            info.itemRenderType(), info.itemGlintRenderType(), info.itemGlintSpecialRenderType(), info.tintIndex(),
            Emission.bakedQuadRadiance(quad, EmissiveSprites.exclusiveSpriteEmission(info.sprite())),
        )
    }.map { (key, quads) -> ItemShape(key.plain, key.glint, key.special, key.tint, key.radiance, shapeOf(quads) ?: return null) }

    private fun shapeOf(quads: List<BakedQuad>): FeatureShape? = FeatureShape.of(quads.size) { face, corner, put ->
        val p = quads[face].position(corner)
        val uv = quads[face].packedUV(corner)
        put(p.x(), p.y(), p.z(), UVPair.unpackU(uv), UVPair.unpackV(uv))
    }
}

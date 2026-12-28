package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.objects.Reference2BooleanFunction
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.mixin.accessor.ModelPartAccessor
import me.snowmii.lumina.scene.SurfaceLayers
import me.snowmii.lumina.scene.TriangleRecord
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.client.resources.model.geometry.ItemQuads
import net.minecraft.resources.Identifier
import org.joml.Vector3f
import java.util.BitSet
import kotlin.math.ceil

/** Local-space quads the GPU poses: per face 4 corner positions, then 4 packed UVs. */
internal class FeatureShape private constructor(val words: IntArray) {
    class LocalEmitters(val count: Int, val floats: FloatArray, val lone: BooleanArray, val tiles: IntArray)

    val faceCount: Int get() = words.size / FACE_WORDS
    private var cachedEmitters: LocalEmitters? = null

    fun localEmitters(): LocalEmitters = cachedEmitters ?: buildLocalEmitters().also { cachedEmitters = it }

    private fun buildLocalEmitters(): LocalEmitters {
        val faces = faceCount
        var floats = FloatArray(faces * LOCAL_STRIDE)
        var lone = BooleanArray(faces)
        var tiles = IntArray(faces)
        var count = 0
        fun append(
            ox: Float, oy: Float, oz: Float,
            e1x: Float, e1y: Float, e1z: Float,
            e2x: Float, e2y: Float, e2z: Float,
            u0: Float, v0: Float, du1: Float, dv1: Float, du2: Float, dv2: Float,
            isLone: Boolean,
        ) {
            val det = du1 * dv2 - dv1 * du2
            if (det == 0f || !det.isFinite()) return
            if (count >= lone.size) {
                floats = floats.copyOf(floats.size * 2)
                lone = lone.copyOf(lone.size * 2)
                tiles = tiles.copyOf(tiles.size * 2)
            }
            val fo = count * LOCAL_STRIDE
            floats[fo] = ox; floats[fo + 1] = oy; floats[fo + 2] = oz
            floats[fo + 3] = e1x; floats[fo + 4] = e1y; floats[fo + 5] = e1z
            floats[fo + 6] = e2x; floats[fo + 7] = e2y; floats[fo + 8] = e2z
            floats[fo + 9] = u0; floats[fo + 10] = v0
            floats[fo + 11] = du1; floats[fo + 12] = dv1; floats[fo + 13] = du2; floats[fo + 14] = dv2
            lone[count] = isLone
            tiles[count] = ceil(v0 + maxOf(0f, dv1, dv2, if (isLone) 0f else dv1 + dv2)).toInt().coerceIn(1, 1 shl 9)
            count++
        }
        for (face in 0..<faces) {
            val base = face * FACE_WORDS
            val x0 = Float.fromBits(words[base]); val y0 = Float.fromBits(words[base + 1]); val z0 = Float.fromBits(words[base + 2])
            val x1 = Float.fromBits(words[base + 3]); val y1 = Float.fromBits(words[base + 4]); val z1 = Float.fromBits(words[base + 5])
            val x2 = Float.fromBits(words[base + 6]); val y2 = Float.fromBits(words[base + 7]); val z2 = Float.fromBits(words[base + 8])
            val x3 = Float.fromBits(words[base + 9]); val y3 = Float.fromBits(words[base + 10]); val z3 = Float.fromBits(words[base + 11])
            val p0 = words[base + POSITION_WORDS]; val p1 = words[base + POSITION_WORDS + 1]
            val p2 = words[base + POSITION_WORDS + 2]; val p3 = words[base + POSITION_WORDS + 3]
            val u0 = TriangleRecord.u(p0); val v0 = TriangleRecord.v(p0)
            val u1 = TriangleRecord.u(p1); val v1 = TriangleRecord.v(p1)
            val u2 = TriangleRecord.u(p2); val v2 = TriangleRecord.v(p2)
            val u3 = TriangleRecord.u(p3); val v3 = TriangleRecord.v(p3)
            val rounding = maxOf(kotlin.math.abs(x2 - x0), kotlin.math.abs(y2 - y0), kotlin.math.abs(z2 - z0)) * (1f / (1 shl 11))
            if (kotlin.math.abs(x3 - (x0 + x2 - x1)) <= rounding &&
                kotlin.math.abs(y3 - (y0 + y2 - y1)) <= rounding &&
                kotlin.math.abs(z3 - (z0 + z2 - z1)) <= rounding &&
                u3 == u0 + u2 - u1 && v3 == v0 + v2 - v1
            ) {
                append(x1, y1, z1, x2 - x1, y2 - y1, z2 - z1, x0 - x1, y0 - y1, z0 - z1, u1, v1, u2 - u1, v2 - v1, u0 - u1, v0 - v1, false)
            } else {
                append(x0, y0, z0, x1 - x0, y1 - y0, z1 - z0, x2 - x0, y2 - y0, z2 - z0, u0, v0, u1 - u0, v1 - v0, u2 - u0, v2 - v0, true)
                append(x2, y2, z2, x3 - x2, y3 - y2, z3 - z2, x0 - x2, y0 - y2, z0 - z2, u2, v2, u3 - u2, v3 - v2, u0 - u2, v0 - v2, true)
            }
        }
        return LocalEmitters(count, floats.copyOf(count * LOCAL_STRIDE), lone.copyOf(count), tiles.copyOf(count))
    }

    fun uvs(face: Int): FloatArray = FloatArray(CORNERS * 2) { i ->
        val packed = words[face * FACE_WORDS + POSITION_WORDS + i / 2]
        if (i % 2 == 0) TriangleRecord.u(packed) else TriangleRecord.v(packed)
    }

    inline fun forEachCorner(face: Int, action: (x: Float, y: Float, z: Float, u: Float, v: Float) -> Unit) {
        val base = face * FACE_WORDS
        for (c in 0..<CORNERS) {
            val uv = words[base + POSITION_WORDS + c]
            action(
                Float.fromBits(words[base + c * 3]), Float.fromBits(words[base + c * 3 + 1]), Float.fromBits(words[base + c * 3 + 2]),
                TriangleRecord.u(uv), TriangleRecord.v(uv),
            )
        }
    }

    companion object {
        private const val CORNERS = 4
        private const val POSITION_WORDS = CORNERS * 3
        const val FACE_WORDS = POSITION_WORDS + CORNERS
        const val LOCAL_STRIDE = 15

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

/** Which texels of a texture show anything. */
internal class DrawnTexels(private val width: Int, private val height: Int, shows: (x: Int, y: Int) -> Boolean) {
    private val texels = BitSet(width * height).also { for (i in 0..<width * height) if (shows(i % width, i / width)) it.set(i) }

    fun within(uvs: FloatArray): Boolean {
        val columns = texelRange(uvs, 0, width)
        return texelRange(uvs, 1, height).any { y ->
            val next = texels.nextSetBit(y * width + columns.first)
            next >= 0 && next <= y * width + columns.last
        }
    }

    private fun texelRange(uvs: FloatArray, axis: Int, size: Int): IntRange {
        val ends = (axis..<uvs.size step 2).map { uvs[it] * size }
        val first = (ends.min() + STORED_UV_ROUNDING * size).toInt().coerceIn(0, size - 1)
        return first..(ceil(ends.max() - STORED_UV_ROUNDING * size).toInt() - 1).coerceIn(first, size - 1)
    }

    private companion object {
        /** Texture coordinates are stored in 16 bits. */
        const val STORED_UV_ROUNDING = 1f / 0xFFFF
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

internal class CompiledCube(val cube: ModelPart.Cube, val boundsHash: Long, val shape: FeatureShape?)

internal class CompiledPart(
    val part: ModelPart,
    val cubes: Array<CompiledCube>,
    val children: Array<CompiledPart>,
    val allParts: Array<ModelPart>,
) {
    fun visibilityMask(): Long {
        var mask = 0L
        val parts = allParts
        for (i in parts.indices) {
            val p = parts[i]
            if (p.visible) mask = mask or (1L shl (i * 2))
            if (p.skipDraw) mask = mask or (1L shl (i * 2 + 1))
        }
        return mask
    }
}

/** Shapes keyed by the vanilla model objects they come from; a resource reload makes new objects. */
internal class FeatureShapes {
    private val compiledRoots = Reference2ObjectOpenHashMap<ModelPart, CompiledPart>()
    private val mappedCubes = Reference2ObjectOpenHashMap<ModelPart.Cube, Reference2ObjectOpenHashMap<UvMapping, Any>>()
    private val glowing = HashMap<Identifier, Reference2BooleanOpenHashMap<FeatureShape>>()
    private val drawn = Reference2ObjectOpenHashMap<DrawnTexels, Reference2ObjectOpenHashMap<FeatureShape, IntArray>>()
    private val items = Reference2ObjectOpenHashMap<ItemQuads, Any>()

    fun clear() {
        compiledRoots.clear(); mappedCubes.clear(); forgetMaterials()
    }

    fun forgetMaterials() {
        items.clear(); glowing.clear(); drawn.clear()
    }

    fun glowsOn(sheet: Identifier, shape: FeatureShape): Boolean =
        glowing.getOrPut(sheet) { Reference2BooleanOpenHashMap() }.computeIfAbsent(
            shape, Reference2BooleanFunction { (0..<shape.faceCount).any { Emission.sheetRadiance(sheet, shape.uvs(it)) > 0f } },
        )

    fun facesDrawnBy(texels: DrawnTexels, shape: FeatureShape): IntArray = drawn.getOrPut(texels) { Reference2ObjectOpenHashMap() }
        .getOrPut(shape) { (0..<shape.faceCount).filter { texels.within(shape.uvs(it)) }.toIntArray() }

    fun compiled(root: ModelPart): CompiledPart = compiledRoots[root] ?: run {
        val parts = ArrayList<ModelPart>()
        val node = compileNode(root, parts)
        val compiled = CompiledPart(node.part, node.cubes, node.children, parts.toTypedArray())
        compiledRoots[root] = compiled
        compiled
    }

    private fun compileNode(part: ModelPart, allParts: ArrayList<ModelPart>): CompiledPart {
        allParts += part
        val access = part as ModelPartAccessor
        val srcCubes = access.`lumina$cubes`()
        val cubes = if (srcCubes.isEmpty()) EMPTY_CUBES else Array(srcCubes.size) { i -> compileCube(srcCubes[i]) }
        val partChildren = access.`lumina$children`()
        val childList = ArrayList<CompiledPart>(partChildren.size)
        for (child in partChildren.values) {
            val c = compileNode(child, allParts)
            if (c.cubes.isNotEmpty() || c.children.isNotEmpty()) childList += c
        }
        val children = if (childList.isEmpty()) EMPTY_COMPILED_PARTS else childList.toTypedArray()
        return CompiledPart(part, cubes, children, EMPTY_PARTS)
    }

    private fun compileCube(cube: ModelPart.Cube): CompiledCube {
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY
        for (poly in cube.polygons) {
            for (v in poly.vertices()) {
                val x = v.worldX(); val y = v.worldY(); val z = v.worldZ()
                if (x < minX) minX = x; if (y < minY) minY = y; if (z < minZ) minZ = z
                if (x > maxX) maxX = x; if (y > maxY) maxY = y; if (z > maxZ) maxZ = z
            }
        }
        return CompiledCube(cube, SurfaceLayers.hashBounds(minX, minY, minZ, maxX, maxY, maxZ), buildCubeShape(cube, null))
    }

    fun cube(cube: ModelPart.Cube, mapping: UvMapping?): FeatureShape? {
        if (mapping == null) return buildCubeShape(cube, null)
        val byMapping = mappedCubes[cube] ?: Reference2ObjectOpenHashMap<UvMapping, Any>(1).also { mappedCubes[cube] = it }
        val cached = byMapping[mapping]
        if (cached != null) return if (cached === NO_SHAPE) null else cached as FeatureShape
        val shape = buildCubeShape(cube, mapping)
        byMapping[mapping] = shape ?: NO_SHAPE
        return shape
    }

    private fun buildCubeShape(cube: ModelPart.Cube, mapping: UvMapping?): FeatureShape? {
        val faces = cube.polygons
        if (cube.javaClass != ModelPart.Cube::class.java || faces.any { it.vertices().size != 4 }) return null
        return FeatureShape.of(faces.size) { face, corner, put ->
            val v = faces[face].vertices()[corner]
            put(v.worldX(), v.worldY(), v.worldZ(), mapping?.getU(v.u()) ?: v.u(), mapping?.getV(v.v()) ?: v.v())
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun item(quads: ItemQuads): List<ItemShape>? {
        val cached = items[quads]
        if (cached != null) return if (cached === NO_SHAPE) null else cached as List<ItemShape>
        val built = group(quads)
        items[quads] = built ?: NO_SHAPE
        return built
    }

    private companion object {
        val NO_SHAPE = Any()
        val EMPTY_PARTS = emptyArray<ModelPart>()
        val EMPTY_CUBES = emptyArray<CompiledCube>()
        val EMPTY_COMPILED_PARTS = emptyArray<CompiledPart>()
    }

    private data class ItemKey(
        val plain: RenderType, val glint: RenderType, val special: RenderType, val tint: Int, val radiance: Float,
    )

    private class LayeredQuad(val quad: BakedQuad, layersBelow: Int, corners: FloatArray) {
        private val lift = FloatArray(3).also {
            TriangleRecord.geometricNormal(
                corners[0], corners[1], corners[2], corners[3], corners[4], corners[5], corners[6], corners[7], corners[8], it,
            )
            for (axis in 0..2) it[axis] *= layersBelow * SurfaceLayers.STEP
        }

        fun corner(corner: Int): Vector3f = quad.position(corner).add(lift[0], lift[1], lift[2], Vector3f())
    }

    private fun layered(quads: List<BakedQuad>): List<LayeredQuad> {
        val layers = SurfaceLayers()
        return quads.map { quad ->
            val corners = FloatArray(12) { quad.position(it / 3).get(it % 3) }
            LayeredQuad(quad, layers.below(corners), corners)
        }
    }

    private fun group(itemQuads: ItemQuads): List<ItemShape>? = layered(itemQuads.all()).groupBy { layer ->
        val quad = layer.quad
        val info = quad.materialInfo()
        ItemKey(
            info.itemRenderType(), info.itemGlintRenderType(), info.itemGlintSpecialRenderType(), info.tintIndex(),
            Emission.bakedQuadRadiance(quad),
        )
    }.map { (key, quads) -> ItemShape(key.plain, key.glint, key.special, key.tint, key.radiance, shapeOf(quads) ?: return null) }

    private fun shapeOf(quads: List<LayeredQuad>): FeatureShape? = FeatureShape.of(quads.size) { face, corner, put ->
        val p = quads[face].corner(corner)
        val uv = quads[face].quad.packedUV(corner)
        put(p.x, p.y, p.z, UVPair.unpackU(uv), UVPair.unpackV(uv))
    }
}

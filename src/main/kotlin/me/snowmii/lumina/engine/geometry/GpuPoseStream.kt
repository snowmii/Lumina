package me.snowmii.lumina.engine.geometry

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.material.EmissiveSprites
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.client.resources.model.geometry.ItemQuads
import net.minecraft.core.Direction
import net.minecraft.world.phys.AABB
import org.joml.Matrix4fc
import kotlin.math.abs

internal class GpuPoseShape private constructor(val faces: IntArray, val bounds: AABB) {
    val faceCount = faces.size / FACE_WORDS
    val triangleCount = faceCount * 2

    companion object {
        const val MAX_CUBE_FACES = 6
        const val MAX_SHAPE_FACES = 0xFFFF
        const val CORNERS = 4
        const val POSITION_WORDS = CORNERS * 3
        const val FACE_WORDS = POSITION_WORDS + CORNERS

        fun capture(cube: ModelPart.Cube, mapping: UvMapping? = null): GpuPoseShape? {
            val polygons = cube.polygons
            if (polygons.isEmpty() || polygons.size > MAX_CUBE_FACES) return null
            val shape = ShapeBuilder(polygons.size)
            for ((face, polygon) in polygons.withIndex()) {
                val vertices = polygon.vertices()
                if (vertices.size != CORNERS) return null
                for ((corner, vertex) in vertices.withIndex()) {
                    val u = if (mapping != null) mapping.getU(vertex.u()) else vertex.u()
                    val v = if (mapping != null) mapping.getV(vertex.v()) else vertex.v()
                    if (!shape.put(face, corner, vertex.worldX(), vertex.worldY(), vertex.worldZ(), u, v)) return null
                }
            }
            return shape.build()
        }

        fun captureBakedQuads(quads: List<BakedQuad>): GpuPoseShape? {
            if (quads.isEmpty() || quads.size > MAX_SHAPE_FACES) return null
            val shape = ShapeBuilder(quads.size)
            for (face in 0 until quads.size) {
                val quad = quads[face]
                for (corner in 0 until CORNERS) {
                    val pos = quad.position(corner)
                    val packedUv = quad.packedUV(corner)
                    val u = UVPair.unpackU(packedUv)
                    val v = UVPair.unpackV(packedUv)
                    if (!shape.put(face, corner, pos.x(), pos.y(), pos.z(), u, v)) return null
                }
            }
            return shape.build()
        }
    }

    private class ShapeBuilder(faces: Int) {
        private val words = IntArray(faces * FACE_WORDS)
        private var minX = Float.POSITIVE_INFINITY
        private var minY = Float.POSITIVE_INFINITY
        private var minZ = Float.POSITIVE_INFINITY
        private var maxX = Float.NEGATIVE_INFINITY
        private var maxY = Float.NEGATIVE_INFINITY
        private var maxZ = Float.NEGATIVE_INFINITY

        fun put(face: Int, corner: Int, x: Float, y: Float, z: Float, u: Float, v: Float): Boolean {
            if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !u.isFinite() || !v.isFinite()) return false
            val faceBase = face * FACE_WORDS
            val positionBase = faceBase + corner * 3
            words[positionBase] = x.toRawBits()
            words[positionBase + 1] = y.toRawBits()
            words[positionBase + 2] = z.toRawBits()
            words[faceBase + POSITION_WORDS + corner] = TriangleRecord.packUv(u.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
            minX = minOf(minX, x); minY = minOf(minY, y); minZ = minOf(minZ, z)
            maxX = maxOf(maxX, x); maxY = maxOf(maxY, y); maxZ = maxOf(maxZ, z)
            return true
        }

        fun build() = GpuPoseShape(words,
            AABB(minX.toDouble(), minY.toDouble(), minZ.toDouble(), maxX.toDouble(), maxY.toDouble(), maxZ.toDouble()))
    }
}

internal class CachedItemGroup(
    val renderTypeNone: RenderType,
    val renderTypeGlint: RenderType,
    val renderTypeSpecial: RenderType,
    val tintIndex: Int,
    val lightEmission: Int,
    val shape: GpuPoseShape,
) {
    fun renderType(foilType: ItemStackRenderState.FoilType): RenderType = when (foilType) {
        ItemStackRenderState.FoilType.NONE -> renderTypeNone
        ItemStackRenderState.FoilType.STANDARD -> renderTypeGlint
        ItemStackRenderState.FoilType.SPECIAL -> renderTypeSpecial
    }
}

internal class CachedBlockPartGroup(val tintIndex: Int, val lightEmission: Int, val shape: GpuPoseShape)

internal class GpuPoseBucket {
    var count = 0
        private set
    var triangleCount = 0
        private set
    var cubeCount = 0
        private set
    var chunkedCount = 0
        private set
    var shapes = arrayOfNulls<GpuPoseShape>(INITIAL_CAPACITY)
        private set
    var transforms = FloatArray(INITIAL_CAPACITY * AFFINE_FLOATS)
        private set
    var packedMaterials = IntArray(INITIAL_CAPACITY)
        private set
    var triangleLayers = IntArray(INITIAL_CAPACITY)
        private set
    var tints = IntArray(INITIAL_CAPACITY)
        private set
    var emissions = FloatArray(INITIAL_CAPACITY)
        private set
    var lightIds = IntArray(INITIAL_CAPACITY)
        private set

    fun add(
        shape: GpuPoseShape, transform: Matrix4fc,
        packedMaterial: Int, triangleLayer: Int, tint: Int, emission: Float,
        offsetX: Float = 0f, offsetY: Float = 0f, offsetZ: Float = 0f,
    ) {
        val index = count
        if (index == shapes.size) grow()
        shapes[index] = shape
        val t = index * AFFINE_FLOATS
        transforms[t] = transform.m00()
        transforms[t + 1] = transform.m10()
        transforms[t + 2] = transform.m20()
        transforms[t + 3] = transform.m30() + offsetX
        transforms[t + 4] = transform.m01()
        transforms[t + 5] = transform.m11()
        transforms[t + 6] = transform.m21()
        transforms[t + 7] = transform.m31() + offsetY
        transforms[t + 8] = transform.m02()
        transforms[t + 9] = transform.m12()
        transforms[t + 10] = transform.m22()
        transforms[t + 11] = transform.m32() + offsetZ
        packedMaterials[index] = packedMaterial
        triangleLayers[index] = triangleLayer
        tints[index] = tint
        emissions[index] = emission
        lightIds[index] = 0
        count = index + 1
        triangleCount += shape.triangleCount
        if (shape.faceCount <= GpuPoseShape.MAX_CUBE_FACES) cubeCount++ else chunkedCount++
    }

    fun includeBounds(
        index: Int, originX: Int, originY: Int, originZ: Int,
        extend: (Double, Double, Double, Double, Double, Double) -> Unit,
    ) {
        val local = checkNotNull(shapes[index]).bounds
        val cx = (local.minX + local.maxX) * 0.5
        val cy = (local.minY + local.maxY) * 0.5
        val cz = (local.minZ + local.maxZ) * 0.5
        val rx = local.maxX - cx
        val ry = local.maxY - cy
        val rz = local.maxZ - cz
        val t = index * AFFINE_FLOATS
        val x = originX + transforms[t] * cx + transforms[t + 1] * cy + transforms[t + 2] * cz + transforms[t + 3]
        val y = originY + transforms[t + 4] * cx + transforms[t + 5] * cy + transforms[t + 6] * cz + transforms[t + 7]
        val z = originZ + transforms[t + 8] * cx + transforms[t + 9] * cy + transforms[t + 10] * cz + transforms[t + 11]
        val dx = abs(transforms[t]) * rx + abs(transforms[t + 1]) * ry + abs(transforms[t + 2]) * rz
        val dy = abs(transforms[t + 4]) * rx + abs(transforms[t + 5]) * ry + abs(transforms[t + 6]) * rz
        val dz = abs(transforms[t + 8]) * rx + abs(transforms[t + 9]) * ry + abs(transforms[t + 10]) * rz
        extend(x - dx, y - dy, z - dz, x + dx, y + dy, z + dz)
    }

    fun clear() {
        for (i in 0 until count) shapes[i] = null
        count = 0
        triangleCount = 0
        cubeCount = 0
        chunkedCount = 0
    }

    private fun grow() {
        val next = shapes.size * 2
        shapes = shapes.copyOf(next)
        transforms = transforms.copyOf(next * AFFINE_FLOATS)
        packedMaterials = packedMaterials.copyOf(next)
        triangleLayers = triangleLayers.copyOf(next)
        tints = tints.copyOf(next)
        emissions = emissions.copyOf(next)
        lightIds = lightIds.copyOf(next)
    }

    companion object {
        const val AFFINE_FLOATS = 12
        private const val INITIAL_CAPACITY = 64
    }
}

internal class GpuParticleBucket {
    var count = 0
        private set
    val triangleCount: Int get() = count * 2
    var floats = FloatArray(INITIAL_CAPACITY * PARTICLE_FLOATS)
        private set
    var packedMaterials = IntArray(INITIAL_CAPACITY)
        private set
    var tints = IntArray(INITIAL_CAPACITY)
        private set
    var emissions = FloatArray(INITIAL_CAPACITY)
        private set
    var lightIds = IntArray(INITIAL_CAPACITY)
        private set

    fun add(
        x: Float, y: Float, z: Float, scale: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
        u0: Float, u1: Float, v0: Float, v1: Float,
        packedMaterial: Int, tintAbgr: Int, emission: Float,
    ) {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !scale.isFinite() ||
            !qx.isFinite() || !qy.isFinite() || !qz.isFinite() || !qw.isFinite() ||
            !u0.isFinite() || !u1.isFinite() || !v0.isFinite() || !v1.isFinite() || !emission.isFinite()) return
        val index = count
        if (index == packedMaterials.size) grow()
        val f = index * PARTICLE_FLOATS
        floats[f] = x
        floats[f + 1] = y
        floats[f + 2] = z
        floats[f + 3] = scale
        floats[f + 4] = qx
        floats[f + 5] = qy
        floats[f + 6] = qz
        floats[f + 7] = qw
        floats[f + 8] = u0
        floats[f + 9] = u1
        floats[f + 10] = v0
        floats[f + 11] = v1
        packedMaterials[index] = packedMaterial
        tints[index] = tintAbgr
        emissions[index] = emission
        lightIds[index] = 0
        count = index + 1
    }

    fun includeBounds(
        index: Int, originX: Int, originY: Int, originZ: Int,
        extend: (Double, Double, Double, Double, Double, Double) -> Unit,
    ) {
        val f = index * PARTICLE_FLOATS
        val x = originX + floats[f].toDouble()
        val y = originY + floats[f + 1].toDouble()
        val z = originZ + floats[f + 2].toDouble()
        val r = abs(floats[f + 3].toDouble()) * SQRT_2
        extend(x - r, y - r, z - r, x + r, y + r, z + r)
    }

    fun clear() {
        count = 0
    }

    private fun grow() {
        val next = packedMaterials.size * 2
        floats = floats.copyOf(next * PARTICLE_FLOATS)
        packedMaterials = packedMaterials.copyOf(next)
        tints = tints.copyOf(next)
        emissions = emissions.copyOf(next)
        lightIds = lightIds.copyOf(next)
    }

    companion object {
        const val PARTICLE_FLOATS = 12
        private const val INITIAL_CAPACITY = 128
        private const val SQRT_2 = 1.4142135623730951
    }
}

internal class GpuPoseStream {
    val opaque = GpuPoseBucket()
    val nonOpaque = GpuPoseBucket()
    val particles = GpuParticleBucket()
    val triangleCount: Int get() = opaque.triangleCount + nonOpaque.triangleCount + particles.triangleCount
    val isEmpty: Boolean get() = opaque.count == 0 && nonOpaque.count == 0 && particles.count == 0

    fun addShape(
        shape: GpuPoseShape, transform: Matrix4fc,
        material: FeatureMaterial, tint: Int, emission: Float,
        offsetX: Float = 0f, offsetY: Float = 0f, offsetZ: Float = 0f,
        validateTransform: Boolean = true,
    ): Boolean {
        if (material.flags and TerrainLayout.PARTICLE_FLAG != 0) return false
        if (validateTransform && !isValidAffine(transform)) return false
        if (!emission.isFinite()) return false
        val bucket = if (material.opaque) opaque else nonOpaque
        bucket.add(shape, transform, material.packed, material.triangleLayer, tint, emission, offsetX, offsetY, offsetZ)
        return true
    }

    fun clear() {
        opaque.clear()
        nonOpaque.clear()
        particles.clear()
    }

    companion object {
        fun isValidAffine(m: Matrix4fc): Boolean =
            m.properties() and Matrix4fc.PROPERTY_AFFINE.toInt() != 0 &&
                m.m00().isFinite() && m.m10().isFinite() && m.m20().isFinite() && m.m30().isFinite() &&
                m.m01().isFinite() && m.m11().isFinite() && m.m21().isFinite() && m.m31().isFinite() &&
                m.m02().isFinite() && m.m12().isFinite() && m.m22().isFinite() && m.m32().isFinite()
        private val DIRECTIONS = Direction.values()
        private val UNCACHEABLE_ITEM: List<CachedItemGroup> = emptyList()
        private val UNCACHEABLE_BLOCK_PART: List<CachedBlockPartGroup> = emptyList()
        private val cubeShapes = Reference2ObjectOpenHashMap<ModelPart.Cube, GpuPoseShape?>()
        private val mappedCubeShapes = Reference2ObjectOpenHashMap<ModelPart.Cube, Reference2ObjectOpenHashMap<UvMapping, GpuPoseShape?>>()
        private val itemShapes = Reference2ObjectOpenHashMap<ItemQuads, List<CachedItemGroup>>()
        private val blockPartShapes = Reference2ObjectOpenHashMap<BlockStateModelPart, List<CachedBlockPartGroup>>()

        fun clearCaches() {
            cubeShapes.clear()
            mappedCubeShapes.clear()
            itemShapes.clear()
            blockPartShapes.clear()
        }

        internal fun shapeForCube(cube: ModelPart.Cube, mapping: UvMapping?): GpuPoseShape? {
            if (mapping == null) {
                val cached = cubeShapes[cube]
                if (cached != null || cubeShapes.containsKey(cube)) return cached
                return GpuPoseShape.capture(cube).also { cubeShapes.put(cube, it) }
            }
            val byMapping = mappedCubeShapes[cube]
                ?: Reference2ObjectOpenHashMap<UvMapping, GpuPoseShape?>(2).also { mappedCubeShapes.put(cube, it) }
            val cached = byMapping[mapping]
            if (cached != null || byMapping.containsKey(mapping)) return cached
            return GpuPoseShape.capture(cube, mapping).also { byMapping.put(mapping, it) }
        }

        fun itemGroups(itemQuads: ItemQuads): List<CachedItemGroup>? {
            val cached = itemShapes[itemQuads]
            if (cached != null) return if (cached === UNCACHEABLE_ITEM) null else cached
            val built = buildItemGroups(itemQuads)
            itemShapes.put(itemQuads, built ?: UNCACHEABLE_ITEM)
            return built
        }

        fun blockPartGroups(part: BlockStateModelPart): List<CachedBlockPartGroup>? {
            val cached = blockPartShapes[part]
            if (cached != null) return if (cached === UNCACHEABLE_BLOCK_PART) null else cached
            val built = buildBlockPartGroups(part)
            blockPartShapes.put(part, built ?: UNCACHEABLE_BLOCK_PART)
            return built
        }

        private data class ItemKey(
            val none: RenderType, val glint: RenderType, val special: RenderType,
            val tintIndex: Int, val lightEmission: Int,
        )

        private data class BlockPartKey(val tintIndex: Int, val lightEmission: Int)

        private fun quadEmission(quad: BakedQuad): Int {
            val info = quad.materialInfo()
            return maxOf(info.lightEmission(), EmissiveSprites.exclusiveSpriteEmission(info.sprite()))
        }

        private fun buildItemGroups(itemQuads: ItemQuads): List<CachedItemGroup>? {
            val all = itemQuads.all()
            if (all.isEmpty()) return emptyList()
            val byKey = LinkedHashMap<ItemKey, ArrayList<BakedQuad>>(2)
            for (i in 0 until all.size) {
                val quad = all[i]
                val info = quad.materialInfo()
                val key = ItemKey(
                    info.itemRenderType(), info.itemGlintRenderType(), info.itemGlintSpecialRenderType(),
                    if (info.isTinted) info.tintIndex() else -1,
                    quadEmission(quad),
                )
                byKey.getOrPut(key) { ArrayList() }.add(quad)
            }
            val result = ArrayList<CachedItemGroup>(byKey.size)
            for ((key, quads) in byKey) {
                val shape = GpuPoseShape.captureBakedQuads(quads) ?: return null
                result.add(CachedItemGroup(key.none, key.glint, key.special, key.tintIndex, key.lightEmission, shape))
            }
            return result
        }

        private fun buildBlockPartGroups(part: BlockStateModelPart): List<CachedBlockPartGroup>? {
            val byKey = LinkedHashMap<BlockPartKey, ArrayList<BakedQuad>>(2)
            fun collect(quads: List<BakedQuad>) {
                for (i in 0 until quads.size) {
                    val quad = quads[i]
                    val key = BlockPartKey(quad.materialInfo().tintIndex(), quadEmission(quad))
                    byKey.getOrPut(key) { ArrayList() }.add(quad)
                }
            }
            for (dir in DIRECTIONS) collect(part.getQuads(dir))
            collect(part.getQuads(null))
            if (byKey.isEmpty()) return emptyList()
            val result = ArrayList<CachedBlockPartGroup>(byKey.size)
            for ((key, quads) in byKey) {
                val shape = GpuPoseShape.captureBakedQuads(quads) ?: return null
                result.add(CachedBlockPartGroup(key.tintIndex, key.lightEmission, shape))
            }
            return result
        }
    }
}

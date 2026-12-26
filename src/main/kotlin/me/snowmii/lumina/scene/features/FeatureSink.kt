package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.SurfaceLayers
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.SectionPos
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import net.minecraft.util.Mth
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Vector3f
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.floor

internal class FeatureMaterial(
    val texture: Int,
    val layer: Int,
    val textureFlags: Int = 0,
    val topology: PrimitiveTopology = PrimitiveTopology.QUADS,
    val unlit: Boolean = false,
    val unculled: Boolean = false,
    val text: Boolean = false,
    val raised: Boolean = false,
    val wrapsV: Boolean = false,
    /** Only dims what it lies on, such as the cracks in a block being broken. */
    val darkens: Boolean = false,
    val defaultColor: Int = -1,
    /** The texture, when parts of it glow by themselves. */
    val glowSheet: Identifier? = null,
    /** For a layer that glows by itself: the few texels of it that show anything. Null until they are read. */
    val drawnTexels: CompletableFuture<DrawnTexels?>? = null,
) {
    val gpuPosable = topology == PrimitiveTopology.QUADS && !text && !unlit && !raised && !wrapsV && defaultColor == -1

    fun isOpaque(alpha: Boolean) = !unlit && layer == TriangleRecord.LAYER_SOLID && !alpha
    fun flags(alpha: Boolean, glows: Boolean): Int = layerWhen(glows) or TriangleRecord.packFeatureMaterial(
        texture,
        textureFlags or (if (wrapsV) TerrainLayout.REPEAT_V_FLAG else 0) or
            (if (darkens) TerrainLayout.DARKENS_FLAG else 0) or
            (if (unlit) TerrainLayout.UNLIT_FLAG else 0) or
            if (alpha) TerrainLayout.VERTEX_ALPHA_FLAG else 0,
    )

    /** Tinted light passes through a dark see-through surface, but one that glows adds its own light in front. */
    private fun layerWhen(glows: Boolean) =
        if (unlit || (glows && layer == TriangleRecord.LAYER_TRANSLUCENT)) TriangleRecord.LAYER_BLENDED else layer
}

/** Turns vanilla vertices into triangle records. A vertex is complete only once the next one starts or the batch ends. */
internal class FeatureSink : VertexConsumer {
    private val positions = FloatArray(CORNERS * 3)
    private val uvs = FloatArray(CORNERS * 2)
    private val colors = IntArray(CORNERS)
    private val corner = Vector3f()
    private var stream: FeatureStream? = null
    private var material: FeatureMaterial? = null
    private var emission = 0f
    private var lightGlows = true
    private var vertexGlow = 0f
    private var quadEmission = 0f
    private var bakedQuad = false
    private var bothSides = false
    private var corners = 0
    private var openVertex = false
    private var reverseStrip = false
    /** The light a finished quad gives off, from its texture coordinates. */
    var quadRadiance: ((FloatArray) -> Float)? = null
    /** Nothing can stand above this height, so what glows there is only looked at. */
    var litBelow = Float.POSITIVE_INFINITY
    /** Where the drawn coordinates start from. */
    val origin = Vector3f()
    private val moved = Matrix4f()
    private val layers = SurfaceLayers()
    private var alreadyThere = false
    /** Surfaces already drawn in the same place, which the next ones must cover. */
    private var layersBelow = 0

    fun begin(target: FeatureStream) {
        stream = target; material = null; corners = 0; openVertex = false; reverseStrip = false; quadRadiance = null; quadEmission = 0f
        litBelow = Float.POSITIVE_INFINITY; origin.zero(); layers.clear()
    }

    /** What [draw] draws is in the scene already, so it is only remembered as lying below whatever comes next. */
    inline fun below(draw: () -> Unit) {
        alreadyThere = true
        try {
            draw()
            finish()
        } finally {
            alreadyThere = false
        }
    }

    fun select(
        next: FeatureMaterial?, emission: Float = 0f, lightGlows: Boolean = true, bothSides: Boolean = false,
        givesLight: Boolean = true,
    ): VertexConsumer {
        finish()
        material = next; this.emission = emission; this.lightGlows = lightGlows; this.bothSides = bothSides
        checkNotNull(stream).givesLight(givesLight)
        return this
    }

    fun finish() {
        finishVertex()
        layersBelow = 0
        corners = 0; reverseStrip = false; vertexGlow = 0f
    }

    val streamPosesOnGpu: Boolean
        get() = checkNotNull(stream).posesOnGpu

    val posesOnGpu: Boolean
        get() = checkNotNull(stream).posesOnGpu && material?.gpuPosable == true && drawnTexels == null

    fun startBox(boundsHash: Long, matrix: Matrix4fc) {
        finish()
        layersBelow = layers.below(boundsHash, matrix)
    }

    val glowSheet: Identifier?
        get() = material?.glowSheet

    val drawnTexels: DrawnTexels?
        get() = material?.drawnTexels?.getNow(null)

    fun face(shape: FeatureShape, face: Int, matrix: Matrix4fc, light: Int, color: Int) = shape.forEachCorner(face) { x, y, z, u, v ->
        matrix.transformPosition(x, y, z, corner)
        addVertex(corner.x, corner.y, corner.z).setColor(color).setUv(u, v).setLight(light)
    }

    fun place(shape: FeatureShape, matrix: Matrix4fc, color: Int) {
        val m = material ?: return
        val alpha = ARGB.alpha(color) != OPAQUE
        val st = checkNotNull(stream)
        val target = if (m.isOpaque(alpha)) st.opaque else st.nonOpaque
        val em = glow()
        val emHalf = if (em > 0f) TriangleRecord.packEmission(em) else 0
        val emWord = if (emHalf in 1..<0x7C00) emHalf or ((st.builder.ownerOrdinal and 0xFFFF) shl 16) else 0
        val lift = layersBelow(m) * SurfaceLayers.STEP
        val liftBits = if (lift != 0f) lift.toRawBits() else 0
        target.add(shape, moved.translation(origin).mul(matrix), m.flags(alpha, emHalf in 1..<0x7C00), ARGB.toABGR(color), emWord, liftBits)
    }

    override fun addVertex(pose: Matrix4fc, x: Float, y: Float, z: Float): VertexConsumer {
        pose.transformPosition(x, y, z, corner)
        return addVertex(corner.x, corner.y, corner.z)
    }

    override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer {
        finishVertex()
        val m = material ?: return this
        positions[corners * 3] = x + origin.x; positions[corners * 3 + 1] = y + origin.y; positions[corners * 3 + 2] = z + origin.z
        uvs[corners * 2] = 0f; uvs[corners * 2 + 1] = 0f
        colors[corners] = m.defaultColor
        openVertex = true
        return this
    }

    private fun finishVertex() {
        if (!openVertex) return
        openVertex = false
        corners++
        when (checkNotNull(material).topology) {
            PrimitiveTopology.QUADS -> if (corners == CORNERS) {
                if (checkNotNull(material).wrapsV) repeatingQuad() else quad()
                corners = 0
            }
            PrimitiveTopology.TRIANGLES -> if (corners == 3) {
                triangle(0, 1, 2); corners = 0
            }
            else -> if (corners == 3) {
                if (reverseStrip) triangle(1, 0, 2) else triangle(0, 1, 2)
                positions.copyInto(positions, 0, 3, 9); uvs.copyInto(uvs, 0, 2, 6); colors.copyInto(colors, 0, 1, 3)
                corners = 2; reverseStrip = !reverseStrip
            }
        }
    }

    /** Cuts a quad with a repeating texture at every section border, so each piece lights what is near it. */
    private fun repeatingQuad() {
        val p = positions.copyOf()
        val t = uvs.copyOf()
        val c = colors.copyOf()
        val near = if (abs(t[3] - t[1]) > abs(t[7] - t[1])) intArrayOf(0, 0, 3, 3) else intArrayOf(0, 1, 1, 0)
        val far = if (near[1] == 0) intArrayOf(1, 1, 2, 2) else intArrayOf(3, 2, 2, 3)
        val atEnd = if (near[1] == 0) booleanArrayOf(false, true, true, false) else booleanArrayOf(false, false, true, true)
        val axis = (0..2).maxBy { abs(p[far[0] * 3 + it] - p[near[0] * 3 + it]) }
        val from = p[near[0] * 3 + axis]
        val to = p[far[0] * 3 + axis]
        val low = minOf(from, to)
        val high = maxOf(from, to)
        var bottom = low
        while (bottom < high) {
            val top = minOf(high, (floor(bottom / SectionPos.SECTION_SIZE) + 1f) * SectionPos.SECTION_SIZE)
            val start = ((if (from < to) bottom else top) - from) / (to - from)
            val end = ((if (from < to) top else bottom) - from) / (to - from)
            for (corner in 0..<CORNERS) {
                val a = near[corner]
                val b = far[corner]
                val at = if (atEnd[corner]) end else start
                for (i in 0..2) positions[corner * 3 + i] = Mth.lerp(at, p[a * 3 + i], p[b * 3 + i])
                for (i in 0..1) uvs[corner * 2 + i] = Mth.lerp(at, t[a * 2 + i], t[b * 2 + i])
                colors[corner] = ARGB.srgbLerp(at, c[a], c[b])
            }
            val whole = floor(minOf(uvs[1], uvs[3], uvs[5], uvs[7]))
            for (corner in 0..<CORNERS) uvs[corner * 2 + 1] = (uvs[corner * 2 + 1] - whole) / TerrainLayout.REPEAT_V_SCALE
            checkNotNull(stream).givesLight(axis != 1 || bottom < litBelow)
            quad()
            bottom = top
        }
    }

    /** The texture repeats once per block, and a face shows one of its tiles. */
    private fun useFirstTile() {
        for (axis in 0..1) {
            var middle = 0f
            for (corner in 0..<CORNERS) middle += uvs[corner * 2 + axis] / CORNERS
            for (corner in 0..<CORNERS) uvs[corner * 2 + axis] = (uvs[corner * 2 + axis] - floor(middle)).coerceIn(0f, 1f)
        }
    }

    private fun quad() {
        val darkens = checkNotNull(material).darkens
        if (bakedQuad || darkens) layersBelow = layers.below(positions)
        if (alreadyThere) return
        if (darkens) useFirstTile()
        val color = colors[0]
        quadRadiance?.let { quadEmission = maxOf(quadEmission, it(uvs)) }
        if (!bakedQuad) glowSheet?.let { quadEmission = maxOf(quadEmission, Emission.sheetRadiance(it, uvs)) }
        if (color == colors[1] && color == colors[2] && color == colors[3]) {
            val m = checkNotNull(material)
            val alpha = ARGB.alpha(color) != OPAQUE
            val glow = glow()
            fun add() = checkNotNull(stream).builder.addFeatureQuad(
                positions, uvs, m.flags(alpha, glow > 0f), ARGB.toABGR(color), glow, !m.isOpaque(alpha), layersBelow(m),
            )
            add()
            if (bothSides) {
                turnAround()
                add()
            }
        } else {
            triangle(0, 1, 2); triangle(2, 3, 0)
        }
        quadEmission = 0f
    }

    private fun turnAround() {
        for (i in 0..2) positions[3 + i] = positions[9 + i].also { positions[9 + i] = positions[3 + i] }
        for (i in 0..1) uvs[2 + i] = uvs[6 + i].also { uvs[6 + i] = uvs[2 + i] }
    }

    private fun triangle(a: Int, b: Int, c: Int) {
        facing(a, b, c)
        if (bothSides) facing(c, b, a)
    }

    private fun facing(a: Int, b: Int, c: Int) {
        val m = checkNotNull(material)
        val color = mean(colors[a], colors[b], colors[c])
        val alpha = ARGB.alpha(color) != OPAQUE
        val glow = glow()
        checkNotNull(stream).builder.addFeatureTriangle(
            positions, a, b, c, uvs, m.flags(alpha, glow > 0f), ARGB.toABGR(color), glow, !m.isOpaque(alpha), layersBelow(m),
        )
    }

    private fun mean(a: Int, b: Int, c: Int): Int {
        var mean = 0
        for (shift in 0..24 step 8) mean = mean or (((a ushr shift and OPAQUE) + (b ushr shift and OPAQUE) + (c ushr shift and OPAQUE)) / 3 shl shift)
        return mean
    }

    private fun glow() = maxOf(emission, quadEmission, vertexGlow)
    private fun layersBelow(m: FeatureMaterial) = layersBelow + if (m.raised) 1 else 0

    override fun putBakedQuad(pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance) {
        if (material == null) return
        finishVertex()
        quadEmission = Emission.bakedQuadRadiance(quad)
        bakedQuad = true
        super.putBakedQuad(pose, quad, instance)
        finishVertex()
        bakedQuad = false
    }

    override fun putBakedQuadWithGlint(pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance, glint: PoseStack.Pose) =
        putBakedQuad(pose, quad, instance)

    override fun setColor(r: Int, g: Int, b: Int, a: Int): VertexConsumer = setColor(ARGB.color(a, r, g, b))
    override fun setColor(color: Int): VertexConsumer {
        colors[corners] = color
        return this
    }

    override fun setUv(u: Float, v: Float): VertexConsumer {
        val tiles = material?.darkens == true
        uvs[corners * 2] = if (tiles) u else u.coerceIn(0f, 1f)
        uvs[corners * 2 + 1] = if (tiles || material?.wrapsV == true) v else v.coerceIn(0f, 1f)
        return this
    }

    override fun setUv2(u: Int, v: Int): VertexConsumer {
        vertexGlow = if (lightGlows) Emission.drawnGlow(u or (v shl Short.SIZE_BITS)) else 0f
        return this
    }

    override fun setUv1(u: Int, v: Int): VertexConsumer = this
    override fun setUv3(u: Float, v: Float): VertexConsumer = this
    override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer = this
    override fun setNormal(pose: PoseStack.Pose, x: Float, y: Float, z: Float): VertexConsumer = this
    override fun setLineWidth(width: Float): VertexConsumer = this

    private companion object {
        const val CORNERS = 4
        const val OPAQUE = 0xFF
    }
}

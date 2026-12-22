package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import net.minecraft.client.renderer.entity.ItemFrameRenderer
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.SectionPos
import net.minecraft.util.ARGB
import net.minecraft.util.LightCoordsUtil
import net.minecraft.util.Mth
import org.joml.Matrix4fc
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
    val defaultColor: Int = -1,
) {
    val gpuPosable = topology == PrimitiveTopology.QUADS && !text && !raised && !wrapsV && defaultColor == -1

    fun isOpaque(alpha: Boolean) = layer == TriangleRecord.LAYER_SOLID && !alpha
    fun flags(alpha: Boolean, direct: Boolean): Int = layer or TriangleRecord.packFeatureMaterial(
        texture,
        textureFlags or (if (wrapsV) TerrainLayout.REPEAT_V_FLAG else 0) or
            (if (alpha) TerrainLayout.VERTEX_ALPHA_FLAG else 0) or if (direct) TerrainLayout.DIRECT_RADIANCE_FLAG else 0,
    )
}

/** Turns vanilla vertices into triangle records. A vertex is complete only once the next one starts or the batch ends. */
internal class FeatureSink : VertexConsumer {
    private val positions = FloatArray(CORNERS * 3)
    private val uvs = FloatArray(CORNERS * 2)
    private val colors = IntArray(CORNERS)
    private var stream: FeatureStream? = null
    private var material: FeatureMaterial? = null
    private var emission = 0f
    private var direct = false
    private var fullBrightGlows = false
    private var fullBright = false
    private var quadEmission = 0f
    private var bothSides = false
    private var corners = 0
    private var openVertex = false
    private var reverseStrip = false
    private var aboveWorld = false
    /** The light a finished quad gives off, from its texture coordinates. */
    var quadRadiance: ((FloatArray) -> Float)? = null
    /** Nothing can stand above this height, so what glows there is only looked at. */
    var litBelow = Float.POSITIVE_INFINITY

    fun begin(target: FeatureStream) {
        stream = target; material = null; corners = 0; openVertex = false; reverseStrip = false; quadRadiance = null; quadEmission = 0f
        litBelow = Float.POSITIVE_INFINITY
    }

    fun select(
        next: FeatureMaterial?, emission: Float = 0f, direct: Boolean = false, fullBrightGlows: Boolean = false, bothSides: Boolean = false,
    ): VertexConsumer {
        finish()
        material = next; this.emission = emission; this.direct = direct; this.fullBrightGlows = fullBrightGlows; this.bothSides = bothSides
        return this
    }

    fun finish() {
        finishVertex()
        corners = 0; reverseStrip = false; fullBright = false
    }

    val posesOnGpu: Boolean
        get() = checkNotNull(stream).posesOnGpu && material?.gpuPosable == true && (emission == 0f || direct)

    fun place(shape: FeatureShape, matrix: Matrix4fc, color: Int) {
        val m = checkNotNull(material)
        val alpha = ARGB.alpha(color) != OPAQUE
        val target = checkNotNull(stream).let { if (m.isOpaque(alpha)) it.opaque else it.nonOpaque }
        target.add(shape, matrix, m.flags(alpha, direct), ARGB.toABGR(color), TriangleRecord.packEmission(emission))
    }

    override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer {
        finishVertex()
        val m = material ?: return this
        positions[corners * 3] = x; positions[corners * 3 + 1] = y; positions[corners * 3 + 2] = z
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
            aboveWorld = axis == 1 && bottom >= litBelow
            quad()
            bottom = top
        }
        aboveWorld = false
    }

    private fun quad() {
        val color = colors[0]
        quadRadiance?.let { quadEmission = it(uvs) }
        if (color == colors[1] && color == colors[2] && color == colors[3]) {
            val m = checkNotNull(material)
            val alpha = ARGB.alpha(color) != OPAQUE
            fun add() = checkNotNull(stream).builder.addFeatureQuad(
                positions, uvs, m.flags(alpha, isDirect()), ARGB.toABGR(color), glow(), !m.isOpaque(alpha), offset(m),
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
        checkNotNull(stream).builder.addFeatureTriangle(
            positions, a, b, c, uvs, m.flags(alpha, isDirect()), ARGB.toABGR(color), glow(), !m.isOpaque(alpha), offset(m),
        )
    }

    private fun mean(a: Int, b: Int, c: Int): Int {
        var mean = 0
        for (shift in 0..24 step 8) mean = mean or (((a ushr shift and OPAQUE) + (b ushr shift and OPAQUE) + (c ushr shift and OPAQUE)) / 3 shl shift)
        return mean
    }

    private fun isDirect() = aboveWorld || direct && quadEmission == 0f
    private fun glow() = maxOf(emission, quadEmission, if (fullBright) Emission.diffuseGlow(1f) else 0f)
    private fun offset(m: FeatureMaterial) = if (m.raised) SURFACE_DEPTH_OFFSET else 0f

    override fun putBakedQuad(pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance) {
        if (material == null) return
        finishVertex()
        quadEmission = Emission.bakedQuadRadiance(quad)
        super.putBakedQuad(pose, quad, instance)
        finishVertex()
    }

    override fun putBakedQuadWithGlint(pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance, glint: PoseStack.Pose) =
        putBakedQuad(pose, quad, instance)

    override fun setColor(r: Int, g: Int, b: Int, a: Int): VertexConsumer = setColor(ARGB.color(a, r, g, b))
    override fun setColor(color: Int): VertexConsumer {
        colors[corners] = color
        return this
    }

    override fun setUv(u: Float, v: Float): VertexConsumer {
        uvs[corners * 2] = u.coerceIn(0f, 1f)
        uvs[corners * 2 + 1] = if (material?.wrapsV == true) v else v.coerceIn(0f, 1f)
        return this
    }

    override fun setUv2(u: Int, v: Int): VertexConsumer {
        val light = u or (v shl Short.SIZE_BITS)
        fullBright = fullBrightGlows && (light == LightCoordsUtil.FULL_BRIGHT || light == GLOWING_MAP)
        return this
    }

    override fun setUv1(u: Int, v: Int): VertexConsumer = this
    override fun setUv3(u: Float, v: Float): VertexConsumer = this
    override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer = this
    override fun setLineWidth(width: Float): VertexConsumer = this

    private companion object {
        const val CORNERS = 4
        const val OPAQUE = 0xFF
        const val SURFACE_DEPTH_OFFSET = 0.002f
        const val GLOWING_MAP = LightCoordsUtil.FULL_BRIGHT - ItemFrameRenderer.BRIGHT_MAP_LIGHT_ADJUSTMENT
    }
}

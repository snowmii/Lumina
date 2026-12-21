package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissiveSprites
import me.snowmii.lumina.scene.writeTriangleRecord
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.entity.ItemFrameRenderer
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.util.ARGB
import net.minecraft.util.LightCoordsUtil
import org.joml.Matrix3x2fc
import org.joml.Matrix4fc
import org.joml.Vector2f
import org.joml.Vector3f
import java.util.BitSet
import kotlin.math.floor

internal const val POSITION_COMPONENTS = 3
internal const val TRIANGLE_CORNERS = 3
internal const val TRIANGLES_PER_QUAD = 2
internal const val QUAD_CORNERS = 4
internal const val UV_COMPONENTS = 2
internal const val CHANNEL_MAX = (1 shl Byte.SIZE_BITS) - 1

internal data class FeatureMaterial(
    val textureIndex: Int,
    val cutout: Boolean,
    val grayscale: Boolean = false,
    val flags: Int = 0,
    val translucent: Boolean = false,
    val materialTextures: Boolean = false,
    val directRadiance: Boolean = false,
) {
    val triangleLayer = TriangleRecord.layerOf(translucent = translucent, cutout = cutout)
    val opaque = triangleLayer == TriangleRecord.LAYER_SOLID && flags and TerrainLayout.VERTEX_ALPHA_FLAG == 0
    val packed = TriangleRecord.featureMaterialBits(
        textureIndex,
        flags or (if (grayscale) TerrainLayout.GRAYSCALE_TEXTURE_FLAG else 0) or
            if (materialTextures) TerrainLayout.MATERIAL_TEXTURES_FLAG else 0,
    )
}

internal class DirectFeatureStream {
    val opaque = DirectMaterialBucket()
    val nonOpaque = DirectMaterialBucket()
    val textureIndices = IntOpenHashSet()
    val triangleCount: Int get() = opaque.triangleCount + nonOpaque.triangleCount
    var hasEmission = false
    var sliceEmitted = false

    fun markEmitted() {
        hasEmission = true
        sliceEmitted = true
    }

    fun clear() {
        opaque.clear()
        nonOpaque.clear()
        textureIndices.clear()
        hasEmission = false
        sliceEmitted = false
    }

    fun beginSlice() {
        opaque.markSlice()
        nonOpaque.markSlice()
        sliceEmitted = false
    }

    fun bucket(key: FeatureMaterial): DirectMaterialBucket {
        textureIndices.add(key.textureIndex)
        return if (key.opaque) opaque else nonOpaque
    }
}

internal class DirectMaterialBucket {
    var quadCount = 0
        private set
    var tailCount = 0
        private set
    var quadVertices = EMPTY_VERTICES
        private set
    var quadRecords = EMPTY_RECORDS
        private set
    var tailVertices = EMPTY_VERTICES
        private set
    var tailRecords = EMPTY_RECORDS
        private set
    /** Shapes the GPU poses after the captured triangles: one [POSED_WORDS] placement each in [posedWords]. */
    var posedCount = 0
        private set
    var posedFaces = 0
        private set
    val posedTriangles: Int get() = posedFaces * TRIANGLES_PER_QUAD
    var posedShapes = arrayOfNulls<FeatureShape>(0)
        private set
    var posedWords = EMPTY_RECORDS
        private set
    var particleCount = 0
        private set
    var particleWords = EMPTY_RECORDS
        private set

    val capturedTriangles: Int get() = quadCount * TRIANGLES_PER_QUAD + tailCount
    val particleTriangles: Int get() = particleCount * TRIANGLES_PER_QUAD
    val totalQuadCount: Int get() = quadCount + posedFaces + particleCount
    val triangleCount: Int get() = capturedTriangles + posedTriangles + particleTriangles
    val recordCount: Int get() = totalQuadCount + tailCount
    val isEmpty: Boolean get() = quadCount == 0 && tailCount == 0 && posedCount == 0 && particleCount == 0

    var sliceQuadStart = 0
        private set
    var sliceTailStart = 0
        private set
    var slicePosedStart = 0
        private set

    private val directRadianceQuads = BitSet()
    private val directRadianceTails = BitSet()

    fun isDirectRadianceQuad(index: Int): Boolean = directRadianceQuads[index]
    fun isDirectRadianceTail(index: Int): Boolean = directRadianceTails[index]

    internal fun clear() {
        quadCount = 0
        tailCount = 0
        posedCount = 0
        posedFaces = 0
        particleCount = 0
        directRadianceQuads.clear()
        directRadianceTails.clear()
        markSlice()
    }

    val sliceEmpty: Boolean get() = quadCount == sliceQuadStart && tailCount == sliceTailStart && posedCount == slicePosedStart

    internal fun markSlice() {
        sliceQuadStart = quadCount
        sliceTailStart = tailCount
        slicePosedStart = posedCount
    }

    internal fun appendParticle(
        x: Float, y: Float, z: Float, scale: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
        u0: Float, u1: Float, v0: Float, v1: Float,
        material: Int, tint: Int, emission: Int,
    ) {
        val needed = (particleCount + 1) * PARTICLE_WORDS
        if (needed > particleWords.size) {
            particleWords = particleWords.copyOf(maxOf(needed, particleWords.size * 2))
        }
        val w = particleCount * PARTICLE_WORDS
        particleWords[w] = x.toRawBits()
        particleWords[w + 1] = y.toRawBits()
        particleWords[w + 2] = z.toRawBits()
        particleWords[w + 3] = scale.toRawBits()
        particleWords[w + 4] = qx.toRawBits()
        particleWords[w + 5] = qy.toRawBits()
        particleWords[w + 6] = qz.toRawBits()
        particleWords[w + 7] = qw.toRawBits()
        particleWords[w + 8] = u0.toRawBits()
        particleWords[w + 9] = u1.toRawBits()
        particleWords[w + 10] = v0.toRawBits()
        particleWords[w + 11] = v1.toRawBits()
        particleWords[w + PARTICLE_MATERIAL] = material
        particleWords[w + PARTICLE_TINT] = tint
        particleWords[w + PARTICLE_EMISSION] = emission
        particleWords[w + PARTICLE_EMISSION + 1] = 0
        particleCount++
    }

    internal fun appendPlacement(shape: FeatureShape, m: Matrix4fc, flags: Int, tint: Int, emission: Int) {
        if (posedCount == posedShapes.size) {
            val capacity = maxOf(1, posedCount * 2)
            posedShapes = posedShapes.copyOf(capacity)
            posedWords = posedWords.copyOf(capacity * POSED_WORDS)
        }
        posedShapes[posedCount] = shape
        val w = posedCount * POSED_WORDS
        putRow(w, m.m00(), m.m10(), m.m20(), m.m30())
        putRow(w + 4, m.m01(), m.m11(), m.m21(), m.m31())
        putRow(w + 8, m.m02(), m.m12(), m.m22(), m.m32())
        posedWords[w + POSED_FLAGS] = flags
        posedWords[w + POSED_TINT] = tint
        posedWords[w + POSED_EMISSION] = emission
        posedCount++
        posedFaces += shape.faceCount
    }

    internal fun appendQuad(positions: FloatArray, records: IntArray, shared: Boolean, directRadiance: Boolean = false) {
        if (shared) {
            val needed = quadCount + 1
            reserveQuads(needed)
            writeQuadVertices(positions, quadVertices, quadCount * FLOATS_PER_QUAD)
            records.copyInto(quadRecords, quadCount * TriangleRecord.UINTS, endIndex = TriangleRecord.UINTS)
            if (directRadiance) directRadianceQuads.set(quadCount) else directRadianceQuads.clear(quadCount)
            quadCount = needed
        } else {
            val needed = tailCount + TRIANGLES_PER_QUAD
            reserveTail(needed)
            writeQuadVertices(positions, tailVertices, tailCount * FLOATS_PER_TRIANGLE)
            records.copyInto(tailRecords, tailCount * TriangleRecord.UINTS)
            if (directRadiance) {
                directRadianceTails.set(tailCount)
                directRadianceTails.set(tailCount + 1)
            } else {
                directRadianceTails.clear(tailCount)
                directRadianceTails.clear(tailCount + 1)
            }
            tailCount = needed
        }
    }

    internal fun appendTriangle(positions: FloatArray, a: Int, b: Int, c: Int, record: IntArray, directRadiance: Boolean = false) {
        val needed = tailCount + 1
        reserveTail(needed)
        val base = tailCount * FLOATS_PER_TRIANGLE
        copyPosition(positions, a, tailVertices, base)
        copyPosition(positions, b, tailVertices, base + POSITION_COMPONENTS)
        copyPosition(positions, c, tailVertices, base + 2 * POSITION_COMPONENTS)
        record.copyInto(tailRecords, tailCount * TriangleRecord.UINTS, endIndex = TriangleRecord.UINTS)
        if (directRadiance) directRadianceTails.set(tailCount) else directRadianceTails.clear(tailCount)
        tailCount = needed
    }

    private fun putRow(at: Int, x: Float, y: Float, z: Float, w: Float) {
        posedWords[at] = x.toRawBits(); posedWords[at + 1] = y.toRawBits()
        posedWords[at + 2] = z.toRawBits(); posedWords[at + 3] = w.toRawBits()
    }

    private fun reserveQuads(needed: Int) {
        if (needed <= quadRecords.size / TriangleRecord.UINTS) return
        val capacity = maxOf(needed, quadCount * 2)
        quadVertices = quadVertices.copyOf(Math.multiplyExact(capacity, FLOATS_PER_QUAD))
        quadRecords = quadRecords.copyOf(Math.multiplyExact(capacity, TriangleRecord.UINTS))
    }

    private fun reserveTail(needed: Int) {
        if (needed <= tailRecords.size / TriangleRecord.UINTS) return
        val capacity = maxOf(needed, tailCount * 2)
        tailVertices = tailVertices.copyOf(Math.multiplyExact(capacity, FLOATS_PER_TRIANGLE))
        tailRecords = tailRecords.copyOf(Math.multiplyExact(capacity, TriangleRecord.UINTS))
    }

    private fun copyPosition(source: FloatArray, vertex: Int, target: FloatArray, offset: Int) {
        val start = vertex * POSITION_COMPONENTS
        target[offset] = source[start]
        target[offset + 1] = source[start + 1]
        target[offset + 2] = source[start + 2]
    }

    private fun writeQuadVertices(positions: FloatArray, target: FloatArray, offset: Int) {
        positions.copyInto(target, offset, endIndex = FLOATS_PER_TRIANGLE)
        positions.copyInto(target, offset + FLOATS_PER_TRIANGLE, startIndex = 2 * POSITION_COMPONENTS)
        positions.copyInto(target, offset + FLOATS_PER_QUAD - POSITION_COMPONENTS, endIndex = POSITION_COMPONENTS)
    }

    companion object {
        /** gpu_pose.comp's Placement: a 3x4 row-major matrix, then face range, flags, tint, output addresses, emission. */
        const val POSED_FIRST_FACE = 12
        const val POSED_FLAGS = POSED_FIRST_FACE + 2
        const val POSED_TINT = POSED_FLAGS + 1
        const val POSED_POSITIONS = POSED_TINT + 1
        const val POSED_EMISSION = POSED_POSITIONS + 4
        const val POSED_WORDS = POSED_EMISSION + 2
        const val PARTICLE_MATERIAL = 12
        const val PARTICLE_TINT = 13
        const val PARTICLE_EMISSION = 14
        const val PARTICLE_WORDS = 16
        const val FLOATS_PER_TRIANGLE = TRIANGLE_CORNERS * POSITION_COMPONENTS
        const val FLOATS_PER_QUAD = TRIANGLES_PER_QUAD * FLOATS_PER_TRIANGLE
        private val EMPTY_VERTICES = FloatArray(0)
        private val EMPTY_RECORDS = IntArray(0)
    }
}

internal class DirectFeatureSink : VertexConsumer {
    private val positions = FloatArray(QUAD_CORNERS * POSITION_COMPONENTS)
    private val uvs = FloatArray(QUAD_CORNERS * UV_COMPONENTS)
    private val colors = IntArray(QUAD_CORNERS)
    private val vertexEmission = FloatArray(QUAD_CORNERS)
    private val transformedPosition = Vector3f()
    private val transformedGlyphPosition = Vector2f()
    private val normal = FloatArray(POSITION_COMPONENTS)
    private val quadRecords = IntArray(TRIANGLES_PER_QUAD * TriangleRecord.UINTS)
    private var targetStream: DirectFeatureStream? = null
    private var material: FeatureMaterial? = null
    private var alphaMaterial: FeatureMaterial? = null
    private var emissionLevel = 0f
    private var emissiveOnFullBright = false
    private var surfaceOffset = false
    private var defaultTint = WHITE_TINT
    private var topology = PrimitiveTopology.QUADS
    private var wrapV = false
    private var corners = 0
    private var hasVertex = false
    private var reverseStrip = false

    fun beginOwner(stream: DirectFeatureStream) {
        discardOwner()
        targetStream = stream
    }

    fun discardOwner() {
        targetStream = null
        material = null
        alphaMaterial = null
        corners = 0
        hasVertex = false
        reverseStrip = false
    }

    fun flush() = finishPrimitive()

    /** Places [shape] under [matrix] for the GPU to pose; only for materials that are no light source. */
    fun placeShape(shape: FeatureShape, matrix: Matrix4fc, material: FeatureMaterial, color: Int, emission: Float) {
        finishPrimitive()
        checkNotNull(targetStream).bucket(material).appendPlacement(
            shape, matrix, material.triangleLayer or material.packed, ARGB.toABGR(color), TriangleRecord.packEmission(emission),
        )
    }

    /** Places a model cube drawn with the selected material, or false when it has to go through [addVertex]. */
    fun placeCube(cube: ModelPart.Cube, matrix: Matrix4fc, light: Int, color: Int, mapping: UvMapping?): Boolean {
        val current = material ?: return false
        val selected = activeMaterial(color)
        val emission = vertexLight(light)
        if (cube.javaClass != ModelPart.Cube::class.java || topology != PrimitiveTopology.QUADS ||
            surfaceOffset || wrapV || defaultTint != WHITE_TINT || current.grayscale || current.flags and TerrainLayout.VERTEX_ALPHA_FLAG.inv() != 0 ||
            !FeatureShapes.posesAs(selected, emission) || !FeatureShapes.isAffine(matrix)
        ) return false
        placeShape(FeatureShapes.cube(cube, mapping) ?: return false, matrix, selected, color, emission)
        return true
    }

    fun select(
        material: FeatureMaterial?,
        alphaMaterial: FeatureMaterial? = null,
        surfaceOffset: Boolean = false,
        emissionLevel: Float = 0f,
        topology: PrimitiveTopology = PrimitiveTopology.QUADS,
        wrapV: Boolean = false,
        emissiveOnFullBright: Boolean = false,
        defaultTint: Int = WHITE_TINT,
    ): VertexConsumer {
        finishPrimitive()
        this.surfaceOffset = surfaceOffset
        this.emissionLevel = emissionLevel
        this.emissiveOnFullBright = emissiveOnFullBright
        this.defaultTint = defaultTint
        this.topology = topology
        this.wrapV = wrapV
        if (this.material !== material) {
            this.material = material
            this.alphaMaterial = alphaMaterial
        } else if (alphaMaterial !== null) {
            this.alphaMaterial = alphaMaterial
        }
        return this
    }

    private fun finishPrimitive() {
        finishVertex()
        if (topology == PrimitiveTopology.TRIANGLE_STRIP) {
            corners = 0
            reverseStrip = false
        } else {
            check(corners == 0) { "Incomplete captured $topology primitive" }
        }
    }

    private fun finishVertex() {
        if (!hasVertex) return
        hasVertex = false
        corners++
        when (topology) {
            PrimitiveTopology.QUADS -> if (corners == QUAD_CORNERS) {
                corners = 0
                offsetSurface(QUAD_CORNERS)
                emitQuad()
            }
            PrimitiveTopology.TRIANGLES -> if (corners == TRIANGLE_CORNERS) {
                corners = 0
                offsetSurface(TRIANGLE_CORNERS)
                emitTriangle(0, 1, 2)
            }
            PrimitiveTopology.TRIANGLE_STRIP -> if (corners == TRIANGLE_CORNERS) {
                if (reverseStrip) emitTriangle(1, 0, 2) else emitTriangle(0, 1, 2)
                positions.copyInto(positions, 0, POSITION_COMPONENTS, TRIANGLE_CORNERS * POSITION_COMPONENTS)
                uvs.copyInto(uvs, 0, UV_COMPONENTS, TRIANGLE_CORNERS * UV_COMPONENTS)
                colors.copyInto(colors, 0, 1, TRIANGLE_CORNERS)
                vertexEmission.copyInto(vertexEmission, 0, 1, TRIANGLE_CORNERS)
                corners = 2
                reverseStrip = !reverseStrip
            }
            else -> error("Captured $topology primitives cannot be traced")
        }
    }

    private fun offsetSurface(vertexCount: Int) {
        if (!surfaceOffset) return
        geometricNormal(0, POSITION_COMPONENTS, 2 * POSITION_COMPONENTS)
        for (i in 0..<vertexCount * POSITION_COMPONENTS) {
            positions[i] += normal[i % POSITION_COMPONENTS] * SURFACE_DEPTH_OFFSET
        }
    }

    private fun emitQuad() {
        val key = activeMaterial(colors[0] and colors[1] and colors[2] and colors[3])
        val particle = key.flags and TerrainLayout.PARTICLE_FLAG != 0
        if (particle && ARGB.alpha(colors[0] or colors[1] or colors[2] or colors[3]) == 0) return
        val emit0 = writeTriangle(key.triangleLayer, 0, 1, 2, key.packed, particle)
        val fourthUv = TriangleRecord.packUv(uvs[3 * UV_COMPONENTS], uvs[3 * UV_COMPONENTS + 1])
        val emit1 = triangleEmission(2, 3, 0)
        val shared = (TriangleRecord.canShareFourthUv(quadRecords, 0, fourthUv) &&
            colors[0] == colors[1] && colors[0] == colors[2] && colors[0] == colors[3] &&
            vertexEmission[0].toRawBits() == vertexEmission[1].toRawBits() &&
            vertexEmission[0].toRawBits() == vertexEmission[2].toRawBits() &&
            vertexEmission[0].toRawBits() == vertexEmission[3].toRawBits() &&
            hasOppositePositionEdges()) || writeSecondIfUnshared(emit1, key.triangleLayer or key.packed)
        val stream = checkNotNull(targetStream)
        if ((emit0 > 0f || emit1 > 0f) && !key.directRadiance) stream.markEmitted()
        stream.bucket(key).appendQuad(positions, quadRecords, shared, key.directRadiance)
    }

    private fun hasOppositePositionEdges(): Boolean {
        for (axis in 0..<POSITION_COMPONENTS) {
            if (positions[POSITION_COMPONENTS + axis] - positions[axis] !=
                positions[2 * POSITION_COMPONENTS + axis] - positions[3 * POSITION_COMPONENTS + axis]
            ) return false
        }
        return true
    }

    private fun emitTriangle(a: Int, b: Int, c: Int) {
        val key = activeMaterial(colors[a] and colors[b] and colors[c])
        val particle = key.flags and TerrainLayout.PARTICLE_FLAG != 0
        if (particle && ARGB.alpha(colors[a] or colors[b] or colors[c]) == 0) return
        val emit = writeTriangle(key.triangleLayer, a, b, c, key.packed, particle)
        val stream = checkNotNull(targetStream)
        if (emit > 0f && !key.directRadiance) stream.markEmitted()
        stream.bucket(key).appendTriangle(positions, a, b, c, quadRecords, key.directRadiance)
    }

    private fun activeMaterial(sharedColorBits: Int): FeatureMaterial {
        val current = checkNotNull(material)
        return if (current.flags and TerrainLayout.VERTEX_ALPHA_FLAG != 0 || ARGB.alpha(sharedColorBits) == CHANNEL_MAX) {
            current
        } else {
            alphaMaterial ?: current.copy(flags = current.flags or TerrainLayout.VERTEX_ALPHA_FLAG).also { alphaMaterial = it }
        }
    }

    private fun geometricNormal(a: Int, b: Int, c: Int) = TriangleRecord.geometricNormal(
        positions[a], positions[a + 1], positions[a + 2],
        positions[b], positions[b + 1], positions[b + 2],
        positions[c], positions[c + 1], positions[c + 2], normal,
    )

    private fun triangleTint(a: Int, b: Int, c: Int): Int {
        val ca = colors[a]; val cb = colors[b]; val cc = colors[c]
        return if (ca == cb && ca == cc) ARGB.toABGR(ca) else TriangleRecord.packUnorm4x8(
            (ARGB.red(ca) + ARGB.red(cb) + ARGB.red(cc)) / TRIANGLE_CHANNEL_MAX,
            (ARGB.green(ca) + ARGB.green(cb) + ARGB.green(cc)) / TRIANGLE_CHANNEL_MAX,
            (ARGB.blue(ca) + ARGB.blue(cb) + ARGB.blue(cc)) / TRIANGLE_CHANNEL_MAX,
            (ARGB.alpha(ca) + ARGB.alpha(cb) + ARGB.alpha(cc)) / TRIANGLE_CHANNEL_MAX,
        )
    }

    private fun triangleEmission(a: Int, b: Int, c: Int): Float =
        (vertexEmission[a] + vertexEmission[b] + vertexEmission[c]) / TRIANGLE_CORNERS

    private fun writeTriangle(layer: Int, a: Int, b: Int, c: Int, packedMaterial: Int, skipTangent: Boolean): Float {
        val uvA = a * UV_COMPONENTS; val uvB = b * UV_COMPONENTS; val uvC = c * UV_COMPONENTS
        val emit = triangleEmission(a, b, c)
        writeTriangleRecord(
            quadRecords, 0, layer or packedMaterial,
            positions, a * POSITION_COMPONENTS, b * POSITION_COMPONENTS, c * POSITION_COMPONENTS,
            uvs, uvA, uvB, uvC, triangleTint(a, b, c), emit, normal, skipTangent = skipTangent,
        )
        return emit
    }

    private fun writeSecondIfUnshared(emit: Float, flags: Int): Boolean {
        writeTriangleRecord(
            quadRecords, TriangleRecord.UINTS, flags or TriangleRecord.FLAG_QUAD_SECOND_TRI,
            positions, 2 * POSITION_COMPONENTS, 3 * POSITION_COMPONENTS, 0,
            uvs, 2 * UV_COMPONENTS, 3 * UV_COMPONENTS, 0,
            triangleTint(2, 3, 0), emit, normal, skipTangent = true,
        )
        quadRecords[TriangleRecord.UINTS + TriangleRecord.TANGENT_WORD] = quadRecords[TriangleRecord.TANGENT_WORD]
        quadRecords[TriangleRecord.UINTS + TriangleRecord.FLAGS_WORD] = quadRecords[TriangleRecord.FLAGS_WORD] or TriangleRecord.FLAG_QUAD_SECOND_TRI
        return TriangleRecord.canShareQuad(quadRecords, 0, TriangleRecord.UINTS)
    }

    override fun putBakedQuad(pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance) {
        if (material == null) return
        val completeQuad = topology == PrimitiveTopology.QUADS
        if (completeQuad) finishPrimitive()
        val matrix = pose.pose()
        val info = quad.materialInfo()
        val quadEmission = Emission.bakedQuadRadiance(quad, EmissiveSprites.exclusiveSpriteEmission(info.sprite()))
        val lightEmission = if (emissiveOnFullBright) info.lightEmission() else 0
        for (corner in 0..<BakedQuad.VERTEX_COUNT) {
            matrix.transformPosition(quad.position(corner), transformedPosition)
            val uv = quad.packedUV(corner)
            val baseEmitted = if (emissiveOnFullBright) vertexLight(instance.getLightCoordsWithEmission(corner, lightEmission))
            else emissionLevel
            if (!completeQuad) finishVertex()
            storeVertex(
                if (completeQuad) corner else corners,
                transformedPosition.x, transformedPosition.y, transformedPosition.z,
                instance.getColor(corner), UVPair.unpackU(uv), UVPair.unpackV(uv), maxOf(baseEmitted, quadEmission),
            )
            if (!completeQuad) hasVertex = true
        }
        if (completeQuad) {
            offsetSurface(QUAD_CORNERS)
            emitQuad()
        }
    }

    override fun putBakedQuadWithGlint(
        pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance, glintPose: PoseStack.Pose,
    ) = putBakedQuad(pose, quad, instance)

    override fun addVertex(
        x: Float, y: Float, z: Float, color: Int, u: Float, v: Float,
        overlay: Int, light: Int, normalX: Float, normalY: Float, normalZ: Float,
    ) {
        finishVertex()
        if (material == null) return
        storeVertex(corners, x, y, z, color, u, v, vertexLight(light))
        hasVertex = true
    }

    override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer {
        finishVertex()
        if (material == null) return this
        storeVertex(corners, x, y, z, defaultTint, 0f, 0f, emissionLevel)
        hasVertex = true
        return this
    }

    override fun addVertex(matrix: Matrix4fc, x: Float, y: Float, z: Float): VertexConsumer {
        matrix.transformPosition(x, y, z, transformedPosition)
        return addVertex(transformedPosition.x, transformedPosition.y, transformedPosition.z)
    }

    override fun addVertexWith2DPose(matrix: Matrix3x2fc, x: Float, y: Float): VertexConsumer {
        matrix.transformPosition(x, y, transformedGlyphPosition)
        return addVertex(transformedGlyphPosition.x, transformedGlyphPosition.y, 0f)
    }

    private fun storeVertex(index: Int, x: Float, y: Float, z: Float, color: Int, u: Float, v: Float, emission: Float) {
        val offset = index * POSITION_COMPONENTS
        positions[offset] = x
        positions[offset + 1] = y
        positions[offset + 2] = z
        colors[index] = color
        vertexEmission[index] = emission
        storeUv(index, u, v)
    }

    override fun setColor(red: Int, green: Int, blue: Int, alpha: Int): VertexConsumer =
        setColor(ARGB.color(alpha, red, green, blue))

    override fun setColor(argb: Int): VertexConsumer {
        colors[corners] = argb
        return this
    }

    override fun setUv(u: Float, v: Float): VertexConsumer {
        storeUv(corners, u, v)
        return this
    }

    private fun storeUv(vertex: Int, u: Float, v: Float) {
        val offset = vertex * UV_COMPONENTS
        uvs[offset] = u.coerceIn(0f, 1f)
        uvs[offset + 1] = (if (wrapV && v !in 0f..1f) v - floor(v) else v).coerceIn(0f, 1f)
    }

    override fun setUv1(u: Int, v: Int): VertexConsumer = this
    override fun setUv2(u: Int, v: Int): VertexConsumer {
        if (emissiveOnFullBright) vertexEmission[corners] = vertexLight(u or (v shl Short.SIZE_BITS))
        return this
    }
    override fun setUv3(u: Float, v: Float): VertexConsumer = this
    override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer = this
    override fun setLineWidth(width: Float): VertexConsumer = this

    private fun vertexLight(light: Int): Float =
        if (emissiveOnFullBright && (light == LightCoordsUtil.FULL_BRIGHT || light == GLOW_MAP_LIGHT)) {
            maxOf(emissionLevel, FULL_BRIGHT_GLOW)
        } else emissionLevel

    companion object {
        private const val WHITE_TINT = -1
        private const val TRIANGLE_CHANNEL_MAX = TRIANGLE_CORNERS * CHANNEL_MAX.toFloat()
        private val FULL_BRIGHT_GLOW = Emission.diffuseGlow(1f)
        private const val GLOW_MAP_LIGHT = LightCoordsUtil.FULL_BRIGHT - ItemFrameRenderer.BRIGHT_MAP_LIGHT_ADJUSTMENT
        private const val SURFACE_DEPTH_OFFSET = 0.002f
    }
}

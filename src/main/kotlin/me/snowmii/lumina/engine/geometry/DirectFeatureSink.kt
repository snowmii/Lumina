package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.material.EmissiveSprites
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.entity.ItemFrameRenderer
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.SectionPos
import net.minecraft.util.ARGB
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.phys.AABB
import org.joml.Matrix3x2fc
import org.joml.Matrix4fc
import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.math.floor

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
    val packed = TriangleRecord.featureMaterialBits(textureIndex,
        flags or (if (grayscale) TerrainLayout.GRAYSCALE_TEXTURE_FLAG else 0) or
            (if (materialTextures) TerrainLayout.MATERIAL_TEXTURES_FLAG else 0) or
            if (directRadiance) TerrainLayout.DIRECT_RADIANCE_FLAG else 0)
}

internal class DirectFeatureStream {
    val opaque = DirectMaterialBucket()
    val nonOpaque = DirectMaterialBucket()
    var originX = 0
        private set
    var originY = 0
        private set
    var originZ = 0
        private set
    var triangleCount = 0
        private set
    private var minX = Double.POSITIVE_INFINITY
    private var minY = Double.POSITIVE_INFINITY
    private var minZ = Double.POSITIVE_INFINITY
    private var maxX = Double.NEGATIVE_INFINITY
    private var maxY = Double.NEGATIVE_INFINITY
    private var maxZ = Double.NEGATIVE_INFINITY

    fun begin(origin: Long) {
        clear()
        originX = SectionPos.sectionToBlockCoord(SectionPos.x(origin))
        originY = SectionPos.sectionToBlockCoord(SectionPos.y(origin))
        originZ = SectionPos.sectionToBlockCoord(SectionPos.z(origin))
    }

    fun clear() {
        opaque.clear()
        nonOpaque.clear()
        triangleCount = 0
        minX = Double.POSITIVE_INFINITY
        minY = Double.POSITIVE_INFINITY
        minZ = Double.POSITIVE_INFINITY
        maxX = Double.NEGATIVE_INFINITY
        maxY = Double.NEGATIVE_INFINITY
        maxZ = Double.NEGATIVE_INFINITY
    }

    fun bucket(key: FeatureMaterial): DirectMaterialBucket = if (key.opaque) opaque else nonOpaque

    fun finishOwner(
        count: Int, x: Int, y: Int, z: Int,
        localMinX: Float, localMinY: Float, localMinZ: Float, localMaxX: Float, localMaxY: Float, localMaxZ: Float,
    ) {
        if (count == 0) return
        triangleCount += count
        minX = minOf(minX, x + localMinX.toDouble())
        minY = minOf(minY, y + localMinY.toDouble())
        minZ = minOf(minZ, z + localMinZ.toDouble())
        maxX = maxOf(maxX, x + localMaxX.toDouble())
        maxY = maxOf(maxY, y + localMaxY.toDouble())
        maxZ = maxOf(maxZ, z + localMaxZ.toDouble())
    }

    fun bounds(): AABB = AABB(minX, minY, minZ, maxX, maxY, maxZ)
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

    val triangleCount: Int get() = quadCount * TRIANGLES_PER_QUAD + tailCount
    val isEmpty: Boolean get() = quadCount == 0 && tailCount == 0

    internal fun clear() {
        quadCount = 0
        tailCount = 0
    }

    internal fun appendQuad(positions: FloatArray, records: IntArray, shared: Boolean, x: Float, y: Float, z: Float) {
        if (shared) {
            val needed = quadCount + 1
            if (needed > quadRecords.size / TriangleRecord.UINTS) {
                val capacity = maxOf(needed, quadCount * 2)
                quadVertices = quadVertices.copyOf(Math.multiplyExact(capacity, FLOATS_PER_QUAD))
                quadRecords = quadRecords.copyOf(Math.multiplyExact(capacity, TriangleRecord.UINTS))
            }
            writeQuadVertices(positions, quadVertices, quadCount * FLOATS_PER_QUAD, x, y, z)
            records.copyInto(quadRecords, quadCount * TriangleRecord.UINTS, endIndex = TriangleRecord.UINTS)
            quadCount = needed
        } else {
            val needed = tailCount + TRIANGLES_PER_QUAD
            reserveTail(needed)
            writeQuadVertices(positions, tailVertices, tailCount * FLOATS_PER_TRIANGLE, x, y, z)
            records.copyInto(tailRecords, tailCount * TriangleRecord.UINTS)
            tailCount = needed
        }
    }

    internal fun appendTriangle(
        positions: FloatArray, a: Int, b: Int, c: Int, record: IntArray,
        x: Float, y: Float, z: Float,
    ) {
        val needed = tailCount + 1
        reserveTail(needed)
        val vertexBase = tailCount * FLOATS_PER_TRIANGLE
        copyPosition(positions, a, tailVertices, vertexBase, x, y, z)
        copyPosition(positions, b, tailVertices, vertexBase + POSITION_COMPONENTS, x, y, z)
        copyPosition(positions, c, tailVertices, vertexBase + 2 * POSITION_COMPONENTS, x, y, z)
        record.copyInto(tailRecords, tailCount * TriangleRecord.UINTS, endIndex = TriangleRecord.UINTS)
        tailCount = needed
    }

    private fun reserveTail(needed: Int) {
        if (needed <= tailRecords.size / TriangleRecord.UINTS) return
        val capacity = maxOf(needed, tailCount * 2)
        tailVertices = tailVertices.copyOf(Math.multiplyExact(capacity, FLOATS_PER_TRIANGLE))
        tailRecords = tailRecords.copyOf(Math.multiplyExact(capacity, TriangleRecord.UINTS))
    }

    private fun copyPosition(
        source: FloatArray, vertex: Int, target: FloatArray, offset: Int,
        x: Float, y: Float, z: Float,
    ) {
        val start = vertex * POSITION_COMPONENTS
        target[offset] = source[start] + x
        target[offset + 1] = source[start + 1] + y
        target[offset + 2] = source[start + 2] + z
    }

    private fun writeQuadVertices(
        positions: FloatArray, target: FloatArray, offset: Int,
        x: Float, y: Float, z: Float,
    ) {
        if (x != 0f || y != 0f || z != 0f) {
            for (vertex in 0..<TRIANGLE_CORNERS) {
                copyPosition(positions, vertex, target, offset + vertex * POSITION_COMPONENTS, x, y, z)
            }
            copyPosition(positions, 2, target, offset + FLOATS_PER_TRIANGLE, x, y, z)
            copyPosition(positions, 3, target, offset + FLOATS_PER_TRIANGLE + POSITION_COMPONENTS, x, y, z)
            copyPosition(positions, 0, target, offset + FLOATS_PER_QUAD - POSITION_COMPONENTS, x, y, z)
            return
        }
        positions.copyInto(target, offset, endIndex = FLOATS_PER_TRIANGLE)
        positions.copyInto(target, offset + FLOATS_PER_TRIANGLE, startIndex = 2 * POSITION_COMPONENTS)
        positions.copyInto(target, offset + FLOATS_PER_QUAD - POSITION_COMPONENTS, endIndex = POSITION_COMPONENTS)
    }

    companion object {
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
    private var ownerX = 0
    private var ownerY = 0
    private var ownerZ = 0
    private var streamX = 0
    private var streamY = 0
    private var streamZ = 0
    private var ownerTriangles = 0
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
    private var minX = Float.POSITIVE_INFINITY
    private var minY = Float.POSITIVE_INFINITY
    private var minZ = Float.POSITIVE_INFINITY
    private var maxX = Float.NEGATIVE_INFINITY
    private var maxY = Float.NEGATIVE_INFINITY
    private var maxZ = Float.NEGATIVE_INFINITY
    private var placementStream: GpuPoseStream? = null
    fun beginOwner(
        stream: DirectFeatureStream, x: Int, y: Int, z: Int,
        placements: GpuPoseStream? = null,
    ) {
        discardOwner()
        placementStream = placements
        ownerX = x
        ownerY = y
        ownerZ = z
        target(stream)
    }

    fun discardOwner() {
        placementStream = null
        targetStream = null
        ownerTriangles = 0
        material = null
        alphaMaterial = null
        corners = 0
        hasVertex = false
        reverseStrip = false
    }

    fun endOwner() {
        finishPrimitive()
        finishTarget()
    }

    private fun target(stream: DirectFeatureStream) {
        targetStream = stream
        streamX = ownerX - stream.originX
        streamY = ownerY - stream.originY
        streamZ = ownerZ - stream.originZ
        minX = Float.POSITIVE_INFINITY
        minY = Float.POSITIVE_INFINITY
        minZ = Float.POSITIVE_INFINITY
        maxX = Float.NEGATIVE_INFINITY
        maxY = Float.NEGATIVE_INFINITY
        maxZ = Float.NEGATIVE_INFINITY
    }

    private fun finishTarget() {
        checkNotNull(targetStream).finishOwner(ownerTriangles, streamX, streamY, streamZ, minX, minY, minZ, maxX, maxY, maxZ)
        ownerTriangles = 0
    }

    fun addParticle(
        x: Float, y: Float, z: Float, scale: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
        u0: Float, u1: Float, v0: Float, v1: Float,
        packedMaterial: Int, argb: Int, emission: Float,
    ) {
        if (ARGB.alpha(argb) == 0) return
        val placements = placementStream ?: return
        placements.particles.add(
            x + streamX.toFloat(),
            y + streamY.toFloat(),
            z + streamZ.toFloat(),
            scale, qx, qy, qz, qw, u0, u1, v0, v1,
            packedMaterial, ARGB.toABGR(argb), emission,
        )
    }

    fun beginSubmit() {
        finishPrimitive()
    }

    fun placeCube(
        cube: ModelPart.Cube, transform: Matrix4fc, light: Int, color: Int, mapping: UvMapping? = null,
    ): Boolean {
        val placements = placementStream ?: return false
        val current = material ?: return false
        if (cube.javaClass != ModelPart.Cube::class.java || topology != PrimitiveTopology.QUADS ||
            surfaceOffset || wrapV || current.grayscale ||
            current.flags and TerrainLayout.VERTEX_ALPHA_FLAG.inv() != 0) return false
        finishPrimitive()
        val shape = GpuPoseStream.shapeForCube(cube, mapping) ?: return false
        val activeMat = activeMaterial(color)
        val abgr = ARGB.toABGR(color)
        return placements.addShape(shape, transform, activeMat, abgr, vertexLight(light),
            streamX.toFloat(), streamY.toFloat(), streamZ.toFloat())
    }

    val hasPlacementStream: Boolean
        get() = placementStream != null

    fun placeShape(
        shape: GpuPoseShape, transform: Matrix4fc, material: FeatureMaterial, color: Int, emission: Float,
        validateTransform: Boolean = true,
    ): Boolean {
        val placements = placementStream ?: return false
        finishPrimitive()
        val abgr = ARGB.toABGR(color)
        return placements.addShape(shape, transform, material, abgr, emission,
            streamX.toFloat(), streamY.toFloat(), streamZ.toFloat(), validateTransform)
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
                advanceStrip()
                corners = 2
                reverseStrip = !reverseStrip
            }
            else -> corners = 0
        }
    }

    private fun advanceStrip() {
        positions.copyInto(positions, 0, POSITION_COMPONENTS, TRIANGLE_CORNERS * POSITION_COMPONENTS)
        uvs.copyInto(uvs, 0, UV_COMPONENTS, TRIANGLE_CORNERS * UV_COMPONENTS)
        colors.copyInto(colors, 0, 1, TRIANGLE_CORNERS)
        vertexEmission.copyInto(vertexEmission, 0, 1, TRIANGLE_CORNERS)
    }

    private fun offsetSurface(vertexCount: Int) {
        if (!surfaceOffset) return
        geometricNormal(0, POSITION_COMPONENTS, 2 * POSITION_COMPONENTS)
        for (index in 0..<vertexCount * POSITION_COMPONENTS) {
            positions[index] += normal[index % POSITION_COMPONENTS] * SURFACE_DEPTH_OFFSET
        }
    }

    private fun emitQuad() {
        val alphaBits = colors[0] and colors[1] and colors[2] and colors[3]
        val key = activeMaterial(alphaBits)
        val particle = key.flags and TerrainLayout.PARTICLE_FLAG != 0
        if (particle && ARGB.alpha(colors[0] or colors[1] or colors[2] or colors[3]) == 0) return
        writeTriangle(key.triangleLayer, 0, 1, 2, key.packed, particle)
        val fourthUv = TriangleRecord.packUv(uvs[3 * UV_COMPONENTS], uvs[3 * UV_COMPONENTS + 1])
        val shared = (TriangleRecord.canShareFourthUv(quadRecords, 0, fourthUv) &&
            hasUniformQuadColorAndEmission() && (particle || hasOppositePositionEdges())) ||
            shareOrWriteQuadSecond(fourthUv, particle)
        checkNotNull(targetStream).bucket(key).appendQuad(positions, quadRecords, shared,
            streamX.toFloat(), streamY.toFloat(), streamZ.toFloat())
        ownerTriangles += TRIANGLES_PER_QUAD
        for (vertex in 0..<QUAD_CORNERS) addVertexBounds(vertex)
    }

    private fun hasUniformQuadColorAndEmission(): Boolean {
        val color = colors[0]
        val emission = vertexEmission[0].toRawBits()
        return color == colors[1] && color == colors[2] && color == colors[3] &&
            emission == vertexEmission[1].toRawBits() && emission == vertexEmission[2].toRawBits() &&
            emission == vertexEmission[3].toRawBits()
    }

    private fun hasOppositePositionEdges(): Boolean {
        for (axis in 0..<POSITION_COMPONENTS) {
            if (positions[POSITION_COMPONENTS + axis] - positions[axis] !=
                positions[2 * POSITION_COMPONENTS + axis] - positions[3 * POSITION_COMPONENTS + axis]) return false
        }
        return true
    }

    private fun emitTriangle(a: Int, b: Int, c: Int) {
        val alphaBits = colors[a] and colors[b] and colors[c]
        val key = activeMaterial(alphaBits)
        val particle = key.flags and TerrainLayout.PARTICLE_FLAG != 0
        if (particle && ARGB.alpha(colors[a] or colors[b] or colors[c]) == 0) return
        writeTriangle(key.triangleLayer, a, b, c, key.packed, particle)
        checkNotNull(targetStream).bucket(key).appendTriangle(positions, a, b, c, quadRecords,
            streamX.toFloat(), streamY.toFloat(), streamZ.toFloat())
        ownerTriangles++
        addVertexBounds(a)
        addVertexBounds(b)
        addVertexBounds(c)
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
        val colorA = colors[a]
        val colorB = colors[b]
        val colorC = colors[c]
        return if (colorA == colorB && colorA == colorC) ARGB.toABGR(colorA) else TriangleRecord.packUnorm4x8(
            (ARGB.red(colorA) + ARGB.red(colorB) + ARGB.red(colorC)) / TRIANGLE_CHANNEL_MAX,
            (ARGB.green(colorA) + ARGB.green(colorB) + ARGB.green(colorC)) / TRIANGLE_CHANNEL_MAX,
            (ARGB.blue(colorA) + ARGB.blue(colorB) + ARGB.blue(colorC)) / TRIANGLE_CHANNEL_MAX,
            (ARGB.alpha(colorA) + ARGB.alpha(colorB) + ARGB.alpha(colorC)) / TRIANGLE_CHANNEL_MAX,
        )
    }

    private fun triangleEmission(a: Int, b: Int, c: Int): Float =
        (vertexEmission[a] + vertexEmission[b] + vertexEmission[c]) / TRIANGLE_CORNERS

    private fun writeTriangle(layer: Int, a: Int, b: Int, c: Int, packedMaterial: Int, skipNormal: Boolean) {
        val uvA = a * UV_COMPONENTS
        val uvB = b * UV_COMPONENTS
        val uvC = c * UV_COMPONENTS
        if (!skipNormal) geometricNormal(a * POSITION_COMPONENTS, b * POSITION_COMPONENTS, c * POSITION_COMPONENTS)
        TriangleRecord.writePackedTint(
            quadRecords, 0, layer or packedMaterial,
            uvs[uvA], uvs[uvA + 1], uvs[uvB], uvs[uvB + 1], uvs[uvC], uvs[uvC + 1],
            if (skipNormal) 0f else normal[0], if (skipNormal) 1f else normal[1], if (skipNormal) 0f else normal[2],
            triangleTint(a, b, c), triangleEmission(a, b, c),
        )
        if (!skipNormal) {
            TriangleRecord.writeTangent(quadRecords, 0,
                positions, a * POSITION_COMPONENTS, b * POSITION_COMPONENTS, c * POSITION_COMPONENTS, uvs, uvA, uvB, uvC)
        }
    }

    private fun shareOrWriteQuadSecond(uv: Int, skipNormal: Boolean): Boolean {
        if (!skipNormal) geometricNormal(2 * POSITION_COMPONENTS, 3 * POSITION_COMPONENTS, 0)
        return TriangleRecord.shareOrWriteQuadSecond(
            quadRecords, uv,
            if (skipNormal) 0f else normal[0], if (skipNormal) 1f else normal[1], if (skipNormal) 0f else normal[2],
            triangleTint(2, 3, 0), triangleEmission(2, 3, 0),
        )
    }

    private fun addVertexBounds(vertex: Int) {
        val offset = vertex * POSITION_COMPONENTS
        val x = positions[offset]
        val y = positions[offset + 1]
        val z = positions[offset + 2]
        minX = minOf(minX, x)
        minY = minOf(minY, y)
        minZ = minOf(minZ, z)
        maxX = maxOf(maxX, x)
        maxY = maxOf(maxY, y)
        maxZ = maxOf(maxZ, z)
    }

    override fun putBakedQuad(pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance) {
        if (material == null) return
        val completeQuad = topology == PrimitiveTopology.QUADS
        if (completeQuad) finishPrimitive()
        val matrix = pose.pose()
        val info = quad.materialInfo()
        val quadEmission = maxOf(info.lightEmission(), EmissiveSprites.exclusiveSpriteEmission(info.sprite())) / MAX_LIGHT_LEVEL
        val lightEmission = if (emissiveOnFullBright) info.lightEmission() else 0
        for (corner in 0..<BakedQuad.VERTEX_COUNT) {
            matrix.transformPosition(quad.position(corner), transformedPosition)
            val uv = quad.packedUV(corner)
            val baseEmitted = if (emissiveOnFullBright) vertexLight(instance.getLightCoordsWithEmission(corner, lightEmission))
                else emissionLevel
            val emitted = maxOf(baseEmitted, quadEmission)
            if (!completeQuad) finishVertex()
            val destination = if (completeQuad) corner else corners
            storeVertex(destination, transformedPosition.x, transformedPosition.y, transformedPosition.z,
                instance.getColor(corner), UVPair.unpackU(uv), UVPair.unpackV(uv), emitted)
            if (!completeQuad) hasVertex = true
        }
        if (completeQuad) {
            offsetSurface(QUAD_CORNERS)
            emitQuad()
        }
    }

    override fun putBakedQuadWithGlint(
        pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance, glintPose: PoseStack.Pose,
    ) {
        // Vanilla's special foil maps its additional UVs through setUv3, which the tracer does not consume.
        putBakedQuad(pose, quad, instance)
    }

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
        // The tracer sampler clamps to edge and triangle records store unsigned Q1.15 UVs.
        uvs[offset] = u.coerceIn(0f, 1f)
        uvs[offset + 1] = (if (wrapV && v !in 0f..1f) v - floor(v) else v).coerceIn(0f, 1f)
    }

    override fun setUv1(u: Int, v: Int): VertexConsumer = this
    override fun setUv2(u: Int, v: Int): VertexConsumer {
        if (emissiveOnFullBright) {
            vertexEmission[corners] = vertexLight(u or (v shl Short.SIZE_BITS))
        }
        return this
    }

    private fun vertexLight(light: Int): Float =
        if (emissiveOnFullBright && (light == LightCoordsUtil.FULL_BRIGHT || light == GLOW_MAP_LIGHT)) {
            maxOf(emissionLevel, 1f)
        } else {
            emissionLevel
        }

    override fun setUv3(u: Float, v: Float): VertexConsumer = this
    override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer = this
    override fun setLineWidth(width: Float): VertexConsumer = this

    companion object {
        private const val WHITE_TINT = -1
        private const val MAX_LIGHT_LEVEL = 15f
        private const val CHANNEL_MAX = (1 shl Byte.SIZE_BITS) - 1
        private const val TRIANGLE_CHANNEL_MAX = TRIANGLE_CORNERS * CHANNEL_MAX.toFloat()
        private const val GLOW_MAP_LIGHT = LightCoordsUtil.FULL_BRIGHT - ItemFrameRenderer.BRIGHT_MAP_LIGHT_ADJUSTMENT
        // Clears LUMINA_RAY_ORIGIN_MAX (0.001) in rt_query.glsl so wall-mounted polygon-offset surfaces
        // stay cleanly in front of coplanar block faces behind them.
        private const val SURFACE_DEPTH_OFFSET = 0.002f
    }
}

private const val POSITION_COMPONENTS = 3
private const val TRIANGLE_CORNERS = 3
private const val TRIANGLES_PER_QUAD = 2
private const val QUAD_CORNERS = 4
private const val UV_COMPONENTS = 2

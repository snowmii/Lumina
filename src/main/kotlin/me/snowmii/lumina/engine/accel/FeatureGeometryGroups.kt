package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import me.snowmii.lumina.engine.geometry.DirectFeatureMesh
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.DirectMaterialBucket
import me.snowmii.lumina.engine.geometry.FeatureMaterial
import me.snowmii.lumina.engine.geometry.FeatureTextureLayer
import me.snowmii.lumina.engine.geometry.FeatureTextureLayers
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import net.minecraft.util.ARGB
import net.minecraft.world.phys.AABB
import java.nio.FloatBuffer
import java.nio.IntBuffer

/** Views the grouped owner data until the source is cleared. */
internal class FeatureBuildPacket(
    val geometries: List<BlasGeometry>,
    val bounds: AccelDebugBlas,
    val textureIndices: IntArray,
    layerBytes: Int,
    private val source: FeatureGeometryGroups,
    private val origin: Long,
) {
    val triangleCount = bounds.triangleCount
    val vertexBytes = TerrainLayout.VERTEX_BYTES * TerrainLayout.VERTICES_PER_TRIANGLE * triangleCount
    val recordBytes = geometries.sumOf(BlasGeometry::recordBytes) + layerBytes

    fun writeVertices(target: FloatBuffer) = source.writeVertices(target, origin)
    fun writeRecords(target: IntBuffer) = source.writeRecords(target)
}

internal class FeatureGeometryGroups {
    private class Part {
        var x = 0
        var y = 0
        var z = 0
        var bucket: DirectMaterialBucket? = null
        var packedLayers = 0

        fun writeTriangleRecords(target: IntBuffer, records: IntArray, count: Int) {
            val start = target.position()
            target.put(records, 0, count * TriangleRecord.UINTS)
            if (packedLayers != 0) {
                for (word in start + TriangleRecord.TANGENT_WORD until target.position() step TriangleRecord.UINTS) {
                    target.put(word, packedLayers)
                }
            }
        }
    }

    private class MaterialParts(val opaque: Boolean) {
        val parts = ArrayList<Part>()
        var quadCount = 0
        var tailCount = 0
        var hasLayers = false

        val isEmpty: Boolean get() = quadCount == 0 && tailCount == 0
        val recordBytes: Long get() = (quadCount.toLong() + tailCount) * TriangleRecord.BYTES

        fun clear() {
            parts.clear()
            quadCount = 0
            tailCount = 0
            hasLayers = false
        }
    }

    private val opaqueGroup = MaterialParts(opaque = true)
    private val nonOpaqueGroup = MaterialParts(opaque = false)
    private val activeGroups = listOf(opaqueGroup, nonOpaqueGroup)
    private val usedTextures = IntOpenHashSet()
    private val layerStacks = LinkedHashMap<FeatureTextureLayers, Int>()
    private var layerBytes = 0
    private val parts = ArrayList<Part>()
    private var partCount = 0
    private var minX = Double.POSITIVE_INFINITY
    private var minY = Double.POSITIVE_INFINITY
    private var minZ = Double.POSITIVE_INFINITY
    private var maxX = Double.NEGATIVE_INFINITY
    private var maxY = Double.NEGATIVE_INFINITY
    private var maxZ = Double.NEGATIVE_INFINITY

    fun clear() {
        if (partCount == 0) return
        opaqueGroup.clear()
        nonOpaqueGroup.clear()
        usedTextures.clear()
        layerStacks.clear()
        layerBytes = 0
        for (index in 0 until partCount) parts[index].bucket = null
        partCount = 0
        minX = Double.POSITIVE_INFINITY
        minY = Double.POSITIVE_INFINITY
        minZ = Double.POSITIVE_INFINITY
        maxX = Double.NEGATIVE_INFINITY
        maxY = Double.NEGATIVE_INFINITY
        maxZ = Double.NEGATIVE_INFINITY
    }

    fun addMesh(mesh: DirectFeatureMesh?, section: Long) = addMesh(
        mesh, blockCoord(SectionPos.x(section)), blockCoord(SectionPos.y(section)), blockCoord(SectionPos.z(section)),
    )

    fun addMesh(mesh: DirectFeatureMesh?, x: Int, y: Int, z: Int) {
        mesh ?: return
        addGeometry(mesh.buckets, mesh.bounds, x, y, z)
    }

    fun addStream(stream: DirectFeatureStream) {
        if (stream.triangleCount != 0) {
            addGeometry(stream.buckets, stream.bounds(), stream.originX, stream.originY, stream.originZ)
        }
    }

    private fun addGeometry(buckets: Map<FeatureMaterial, DirectMaterialBucket>, bounds: AABB, x: Int, y: Int, z: Int) {
        val previousPartCount = partCount
        for ((material, geometry) in buckets) {
            if (geometry.quadCount == 0 && geometry.tailCount == 0) continue
            if (partCount == parts.size) parts.add(Part())
            val part = parts[partCount++]
            part.x = x
            part.y = y
            part.z = z
            part.bucket = geometry
            usedTextures.add(material.textureIndex)
            val opaque = material.triangleLayer == TriangleRecord.LAYER_SOLID &&
                material.flags and TerrainLayout.VERTEX_ALPHA_FLAG == 0
            val group = if (opaque) opaqueGroup else nonOpaqueGroup
            val layers = material.layers
            part.packedLayers = if (layers == null) 0 else {
                group.hasLayers = true
                LAYER_STACK_BIT or layerStacks.getOrPut(layers) {
                    for (mask in layers.masks) usedTextures.add(mask.textureIndex)
                    val offset = layerBytes
                    val words = LAYER_HEADER_WORDS + layers.count * WORDS_PER_LAYER
                    layerBytes = Math.addExact(offset, words * Int.SIZE_BYTES)
                    offset
                }
            }
            group.parts.add(part)
            group.quadCount += geometry.quadCount
            group.tailCount += geometry.tailCount
        }
        if (partCount == previousPartCount) return
        minX = minOf(minX, x + bounds.minX)
        minY = minOf(minY, y + bounds.minY)
        minZ = minOf(minZ, z + bounds.minZ)
        maxX = maxOf(maxX, x + bounds.maxX)
        maxY = maxOf(maxY, y + bounds.maxY)
        maxZ = maxOf(maxZ, z + bounds.maxZ)
    }

    fun pack(origin: Long): FeatureBuildPacket? {
        if (opaqueGroup.isEmpty && nonOpaqueGroup.isEmpty) return null
        val geometries = ArrayList<BlasGeometry>(2)
        var triangles = 0
        var recordsToLayers = opaqueGroup.recordBytes + nonOpaqueGroup.recordBytes
        for (group in activeGroups) {
            if (group.isEmpty) continue
            val count = group.quadCount * TRIANGLES_PER_QUAD + group.tailCount
            geometries.add(BlasGeometry(count, group.opaque, group.quadCount,
                TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, TerrainLayout.INDEXED_TEXTURE_FLAG,
                layerOffset = if (group.hasLayers) Math.toIntExact(recordsToLayers) else 0))
            triangles += count
            recordsToLayers -= group.recordBytes
        }
        val x = blockCoord(SectionPos.x(origin))
        val y = blockCoord(SectionPos.y(origin))
        val z = blockCoord(SectionPos.z(origin))
        val bounds = AccelDebugBlas(x, y, z, x + SECTION_BLOCK_SIZE, y + SECTION_BLOCK_SIZE, z + SECTION_BLOCK_SIZE,
            triangles, geometryBounds = AABB(minX, minY, minZ, maxX, maxY, maxZ))
        return FeatureBuildPacket(geometries, bounds, usedTextures.toIntArray(), layerBytes, this, origin)
    }

    fun writeVertices(target: FloatBuffer, origin: Long) {
        val x = blockCoord(SectionPos.x(origin))
        val y = blockCoord(SectionPos.y(origin))
        val z = blockCoord(SectionPos.z(origin))
        for (group in activeGroups) {
            if (group.isEmpty) continue
            val parts = group.parts
            for (part in parts) {
                val bucket = requireNotNull(part.bucket)
                val size = bucket.quadCount * DirectMaterialBucket.FLOATS_PER_QUAD
                writePositions(target, bucket.quadVertices, size, part, x, y, z)
            }
            for (part in parts) {
                val bucket = requireNotNull(part.bucket)
                val size = bucket.tailCount * DirectMaterialBucket.FLOATS_PER_TRIANGLE
                writePositions(target, bucket.tailVertices, size, part, x, y, z)
            }
        }
    }

    fun writeRecords(target: IntBuffer) {
        for (group in activeGroups) {
            if (group.isEmpty) continue
            val parts = group.parts
            for (part in parts) {
                val bucket = requireNotNull(part.bucket)
                part.writeTriangleRecords(target, bucket.quadRecords, bucket.quadCount)
            }
            for (part in parts) {
                val bucket = requireNotNull(part.bucket)
                part.writeTriangleRecords(target, bucket.tailRecords, bucket.tailCount)
            }
        }
        for (layers in layerStacks.keys) {
            val substrate = layers.substrate
            target.put(layers.count)
            target.put(if (substrate == null) 0 else 1)
            if (substrate != null) writeLayer(target, substrate)
            for (mask in layers.masks) writeLayer(target, mask)
        }
    }

    private fun writeLayer(target: IntBuffer, layer: FeatureTextureLayer) {
        target.put(layer.u0.toRawBits()).put(layer.v0.toRawBits()).put(layer.u1.toRawBits()).put(layer.v1.toRawBits())
        target.put(layer.textureIndex).put(ARGB.toABGR(layer.tint))
    }

    private fun writePositions(target: FloatBuffer, positions: FloatArray, size: Int, part: Part,
        originX: Int, originY: Int, originZ: Int) {
        if (size == 0) return
        val x = (part.x - originX).toFloat()
        val y = (part.y - originY).toFloat()
        val z = (part.z - originZ).toFloat()
        if (x == 0f && y == 0f && z == 0f) {
            target.put(positions, 0, size)
            return
        }
        for (index in 0 until size step POSITION_COMPONENTS) {
            target.put(positions[index] + x)
            target.put(positions[index + 1] + y)
            target.put(positions[index + 2] + z)
        }
    }

    private companion object {
        const val POSITION_COMPONENTS = 3
        const val TRIANGLES_PER_QUAD = DirectMaterialBucket.FLOATS_PER_QUAD / DirectMaterialBucket.FLOATS_PER_TRIANGLE
        const val LAYER_HEADER_WORDS = 2
        const val WORDS_PER_LAYER = 6
        const val LAYER_STACK_BIT = Int.MIN_VALUE

        fun blockCoord(section: Int): Int = SectionPos.sectionToBlockCoord(section)
    }
}

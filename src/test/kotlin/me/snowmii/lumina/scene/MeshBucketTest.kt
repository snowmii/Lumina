package me.snowmii.lumina.scene

import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.materials.AtlasAlphaMask
import me.snowmii.lumina.scene.terrain.OpacityMicromapData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class MeshBucketTest {
    @Test
    fun quadPrefixesPreservePerPrimitiveUvsEmitterDataAndMicromaps() {
        val rect = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val skew = rect.copyOf().apply { this[6] = 0.25f }
        val colors = FloatArray(12) { 1f }
        val rain = 0xF731
        val builder = MeshBucketBuilder()
        fun addQuad(x: Float, opaque: Boolean, uv: FloatArray, shared: Boolean, nonplanar: Boolean = false) {
            val vertices = floatArrayOf(x, 1f, 1f, x, 2f, 1f, x + 1f, 2f, 1f, x + 1f, 1f,
                if (nonplanar) 2f else 1f)
            if (shared) {
                builder.appendQuad(vertices, uv, colors, opaque, false, 2f, !opaque, false, 0, rain)
            } else {
                builder.appendTri(vertices, uv, colors, 0, 1, 2, opaque, false, 2f, !opaque,
                    cornerRainReach = rain)
                builder.appendTri(vertices, uv, colors, 2, 3, 0, opaque, false, 2f, !opaque,
                    faceFlags = TriangleRecord.FLAG_QUAD_SECOND_TRI, cornerRainReach = rain)
            }
        }
        addQuad(1f, true, skew, shared = true)
        addQuad(2f, false, rect, shared = true)
        addQuad(3f, true, rect, shared = true)
        addQuad(4f, false, rect, shared = true, nonplanar = true)
        val shared = builder.build()
        builder.clear()
        addQuad(3f, true, rect, shared = false)
        addQuad(1f, true, skew, shared = false)
        addQuad(2f, false, rect, shared = false)
        addQuad(4f, false, rect, shared = false, nonplanar = true)
        val reference = builder.build()
        assertContentEquals(reference.vertices, shared.vertices)
        for (primitive in 0..<shared.triangleCount) {
            assertEquals(reference.flags(primitive), shared.flags(primitive))
            for (corner in 0..2) {
                val expected = reference.packedUv(primitive, corner)
                assertEquals(expected, shared.packedUv(primitive, corner))
            }
        }
        val referenceLights = SectionEmitters.collect(0L, reference).lights
        val sharedLights = SectionEmitters.collect(0L, shared).lights
        assertEquals(referenceLights.map { it.origin }, sharedLights.map { it.origin })
        assertEquals(referenceLights.map { it.quads }, sharedLights.map { it.quads })
        for (primitive in 0 until shared.triangleCount) {
            assertEquals(
                TriangleRecord.emitterOrdinal(reference.records, reference.recordOffset(primitive)),
                TriangleRecord.emitterOrdinal(shared.records, shared.recordOffset(primitive)),
            )
        }
        val mask = AtlasAlphaMask(2, 2, intArrayOf(0xFF, 0xFF0000))
        val referenceOpacity = OpacityMicromapData.bake(reference, mask, 12)
        val sharedOpacity = OpacityMicromapData.bake(shared, mask, 12)
        assertContentEquals(referenceOpacity.indices, sharedOpacity.indices)
        assertEquals(referenceOpacity.layout.geometryUsage.map { it.toList() }, sharedOpacity.layout.geometryUsage.map { it.toList() })
    }

    @Test
    fun deduplicatedHalfKeepsItsOwnRecordAndRainCornerOrder() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f)
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val colors = FloatArray(12) { 1f }
        val mesh = MeshBucketBuilder().apply {
            appendTri(vertices, uv, colors, 0, 1, 2, true, false, 0f)
            appendQuad(vertices, uv, colors, true, false, 0f, false, false, 0, 0xF731)
        }.build()
        assertEquals(0xF731, mesh.flags(1) ushr Short.SIZE_BITS)
        assertEquals(TriangleRecord.FLAG_QUAD_SECOND_TRI, mesh.flags(1) and TriangleRecord.FLAG_QUAD_SECOND_TRI)
    }
}

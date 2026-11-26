package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.gi.sectionNeeAtTriangles
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class SectionAccelArraysTest {
    @Test
    fun fallbackBlasIsPreparedBeforeRenderUpload() {
        val vertices = FloatArray(18) { it.toFloat() }
        val prepared = prepareBlas(
            SectionAccelArrays(vertices, IntArray(TriangleRecord.UINTS * 2), 1, 1))

        assertContentEquals(vertices, prepared.vertices)
        assertContentEquals(intArrayOf(1, 1), prepared.geometryCounts)
        assertEquals(2, prepared.triangleCount)
    }

    @Test
    fun sectionGeometryUsesFixedOpaqueAndFallbackGeometries() {
        val prepared = prepareBlas(SectionAccelArrays(FloatArray(18), IntArray(TriangleRecord.UINTS * 2), 1, 1))
        assertEquals(2, prepared.geometryCounts.size)
        assertEquals(TerrainLayout.GEOMETRIES_PER_SLOT, prepared.geometryCounts.size)
    }

    @Test
    fun quadPrefixesPreservePerPrimitiveUvsEmitterDataAndMicromaps() {
        val rect = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val skew = rect.copyOf().apply { this[6] = 0.25f }
        val colors = FloatArray(12) { 1f }
        val rain = 0xF731
        val builder = PackedTrianglesBuilder()
        fun addQuad(x: Float, opaque: Boolean, uv: FloatArray, shared: Boolean, nonplanar: Boolean = false) {
            val vertices = floatArrayOf(x, 1f, 1f, x, 2f, 1f, x + 1f, 2f, 1f, x + 1f, 1f,
                if (nonplanar) 2f else 1f)
            if (shared) {
                builder.appendQuad(vertices, uv, colors, opaque, false, 2f, 0, !opaque, false, 0, rain)
            } else {
                builder.appendTri(vertices, uv, colors, 0, 1, 2, opaque, false, 2f, 0, !opaque,
                    cornerRainReach = rain)
                builder.appendTri(vertices, uv, colors, 2, 3, 0, opaque, false, 2f, 0, !opaque,
                    faceFlags = TriangleRecord.FLAG_QUAD_SECOND_TRI, cornerRainReach = rain)
            }
        }
        addQuad(1f, true, skew, shared = true)
        addQuad(2f, false, rect, shared = true)
        addQuad(3f, true, rect, shared = true)
        addQuad(4f, false, rect, shared = true, nonplanar = true)
        val shared = packHwSectionAccel(builder.buildHw())
        builder.clear()
        addQuad(3f, true, rect, shared = false)
        addQuad(1f, true, skew, shared = false)
        addQuad(2f, false, rect, shared = false)
        addQuad(4f, false, rect, shared = false, nonplanar = true)
        val reference = packHwSectionAccel(builder.buildHw())
        assertEquals(1, shared.opaqueQuadCount)
        assertEquals(1, shared.nonOpaqueQuadCount)
        assertEquals(6 * TriangleRecord.UINTS, shared.attrs.size)
        assertContentEquals(reference.vertices, shared.vertices)
        for (primitive in 0..<shared.triangleCount) {
            assertEquals(reference.flags(primitive), shared.flags(primitive))
            for (corner in 0..2) {
                val expected = TriangleRecord.packedUv(reference.attrs, reference.recordOffset(primitive), corner)
                assertEquals(expected, TriangleRecord.packedUv(shared.attrs, shared.recordOffset(primitive),
                    corner, shared.sharedSecond(primitive)))
            }
        }
        assertContentEquals(sectionNeeAtTriangles(reference), sectionNeeAtTriangles(shared))
        val mask = AtlasAlphaMask(2, 2, intArrayOf(0xFF, 0xFF0000))
        val referenceOpacity = OpacityMicromapData.bake(prepareBlas(reference), reference, mask)
        val sharedOpacity = OpacityMicromapData.bake(prepareBlas(shared), shared, mask)
        assertEquals(8, sharedOpacity.indices.size)
        assertContentEquals(referenceOpacity.indices, sharedOpacity.indices)
        assertContentEquals(referenceOpacity.geometryUsage, sharedOpacity.geometryUsage)
    }

    @Test
    fun deduplicatedHalfKeepsItsOwnRecordAndRainCornerOrder() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f)
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val colors = FloatArray(12) { 1f }
        val packed = PackedTrianglesBuilder().apply {
            appendTri(vertices, uv, colors, 0, 1, 2, true, false, 0f, 0)
            appendQuad(vertices, uv, colors, true, false, 0f, 0, false, false, 0, 0xF731)
        }.buildHw()
        val accel = packHwSectionAccel(packed)
        assertEquals(0, accel.opaqueQuadCount)
        assertEquals(2 * TriangleRecord.UINTS, accel.attrs.size)
        assertEquals((0xF731 shl Short.SIZE_BITS) or TriangleRecord.FLAG_TANGENT or
            TriangleRecord.FLAG_QUAD_SECOND_TRI, accel.flags(1))
    }
}

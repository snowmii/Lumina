package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.PackedTrianglesBuilder
import me.snowmii.lumina.engine.accel.terrain.cornerRainReach
import me.snowmii.lumina.engine.accel.terrain.packHwSectionAccel
import me.snowmii.lumina.engine.accel.terrain.prepareBlas
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.material.opacity.AtlasAlphaMask
import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class SectionAccelArraysTest {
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
        val shared = packHwSectionAccel(builder.borrowHw())
        builder.clear()
        addQuad(3f, true, rect, shared = false)
        addQuad(1f, true, skew, shared = false)
        addQuad(2f, false, rect, shared = false)
        addQuad(4f, false, rect, shared = false, nonplanar = true)
        val reference = packHwSectionAccel(builder.borrowHw())
        assertContentEquals(reference.vertices, shared.vertices)
        for (primitive in 0..<shared.triangleCount) {
            assertEquals(reference.flags(primitive), shared.flags(primitive))
            for (corner in 0..2) {
                val expected = TriangleRecord.packedUv(reference.attrs, reference.recordOffset(primitive), corner)
                assertEquals(expected, TriangleRecord.packedUv(shared.attrs, shared.recordOffset(primitive),
                    corner, shared.sharedSecond(primitive)))
            }
        }
        val referenceLights = SectionLights.collect(0L, reference).lights
        val sharedLights = SectionLights.collect(0L, shared).lights
        assertEquals(referenceLights.map { it.origin }, sharedLights.map { it.origin })
        assertEquals(referenceLights.map { it.quads }, sharedLights.map { it.quads })
        for (primitive in 0 until shared.triangleCount) {
            assertEquals(TriangleRecord.emitterOrdinal(reference.attrs, reference.recordOffset(primitive)),
                TriangleRecord.emitterOrdinal(shared.attrs, shared.recordOffset(primitive)))
        }
        val mask = AtlasAlphaMask(2, 2, intArrayOf(0xFF, 0xFF0000))
        val referenceOpacity = OpacityMicromapData.bake(prepareBlas(reference), reference, mask, 12)
        val sharedOpacity = OpacityMicromapData.bake(prepareBlas(shared), shared, mask, 12)
        assertContentEquals(referenceOpacity.indices, sharedOpacity.indices)
        assertEquals(referenceOpacity.geometryUsage.map { it.toList() }, sharedOpacity.geometryUsage.map { it.toList() })
    }

    @Test
    fun deduplicatedHalfKeepsItsOwnRecordAndRainCornerOrder() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f)
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val colors = FloatArray(12) { 1f }
        val packed = PackedTrianglesBuilder().apply {
            appendTri(vertices, uv, colors, 0, 1, 2, true, false, 0f, 0)
            appendQuad(vertices, uv, colors, true, false, 0f, 0, false, false, 0, 0xF731)
        }.borrowHw()
        val accel = packHwSectionAccel(packed)
        assertEquals(0xF731, accel.flags(1) ushr Short.SIZE_BITS)
        assertEquals(TriangleRecord.FLAG_QUAD_SECOND_TRI, accel.flags(1) and TriangleRecord.FLAG_QUAD_SECOND_TRI)
    }
}

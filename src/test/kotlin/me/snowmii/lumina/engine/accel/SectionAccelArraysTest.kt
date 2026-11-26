package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.TriangleRecord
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
}

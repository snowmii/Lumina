package me.snowmii.lumina.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.minecraft.client.renderer.chunk.ChunkSectionLayer

class GeometryStoreTest {
    @Test
    fun primitivePairsKeepQuadIdentity() {
        assertEquals(0, 0 shr 1)
        assertEquals(0, 1 shr 1)
        assertEquals(1, 2 shr 1)
        assertEquals(7, 15 shr 1)
    }

    @Test
    fun sectionGeometryTableKeepsGeometryIndexLocalToSectionSlot() {
        assertEquals(0, geometryTableIndex(0, 0))
        assertEquals(1, geometryTableIndex(0, 1))
        assertEquals(2, geometryTableIndex(1, 0))
        assertNotEquals(geometryTableIndex(1, 0), geometryTableIndex(0, 1))
    }

    @Test
    fun fractionalOffsetsAndOutputLayerStayDistinctInTriangleKeys() {
        val vertices = floatArrayOf(0.25f, 0f, 0f, 1.25f, 0f, 0f, 0.25f, 1f, 0f)
        val uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val samePositionDifferentUv = uvs.copyOf().also { it[2] = 0.5f }
        assertNotEquals(
            GeometryCapture.triangleKey(vertices, uvs, 0, 1, 2, ChunkSectionLayer.SOLID),
            GeometryCapture.triangleKey(vertices, samePositionDifferentUv, 0, 1, 2, ChunkSectionLayer.SOLID),
        )
        assertNotEquals(
            GeometryCapture.triangleKey(vertices, uvs, 0, 1, 2, ChunkSectionLayer.SOLID),
            GeometryCapture.triangleKey(vertices, uvs, 0, 1, 2, ChunkSectionLayer.TRANSLUCENT),
        )
        assertTrue(vertices[0] != vertices[0].toInt().toFloat())
    }

    @Test
    fun staleEpochCannotPublishCapture() {
        val before = GeometryStore.epoch()
        GeometryStore.clear()
        assertNull(GeometryStore.withCurrentEpoch(before) { true })
    }

    @Test
    fun sourceAreaSumsPrimitivePairs() {
        val data = floatArrayOf(
            0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f,
            0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f,
        )
        assertEquals(1f, triangleArea(data, 0) + triangleArea(data, 9), 1e-6f)
    }

    @Test
    fun reloadEpochStartsEmptyAppendOnlyStore() {
        val before = GeometryStore.epoch()
        GeometryStore.clear()
        assertEquals(before + 1, GeometryStore.epoch())
        assertEquals(0, GeometryStore.meshes().size)
        assertEquals(0, GeometryStore.vertexData().size)
        assertEquals(0, GeometryStore.attributeData().size)
    }
}

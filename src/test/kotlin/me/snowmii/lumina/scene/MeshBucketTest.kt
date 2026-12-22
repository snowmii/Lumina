package me.snowmii.lumina.scene

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MeshBucketTest {
    private val unitQuad = floatArrayOf(
        0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f,
    )
    private val unitUv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
    private fun MeshBucket.recordFlags(tri: Int) = TriangleRecord.flags(records, recordOffset(tri))

    @Test
    fun parallelogramQuadSharesSingleRecordWithOpaquePrefix() {
        val b = MeshBucketBuilder()
        b.addQuad(unitQuad, unitUv, TriangleRecord.LAYER_CUTOUT)
        b.addQuad(unitQuad, unitUv, TriangleRecord.LAYER_SOLID)
        val mesh = b.build()
        assertEquals(1, mesh.opaqueQuadCount)
        assertEquals(2, mesh.opaqueTriCount)
        assertEquals(1, mesh.nonOpaqueQuadCount)
        assertEquals(2, mesh.nonOpaqueTriCount)
        assertEquals(2, mesh.recordCount)
        assertEquals(0, mesh.recordOffset(0))
        assertEquals(0, mesh.recordOffset(1))
        assertFalse(mesh.sharedSecond(0))
        assertTrue(mesh.sharedSecond(1))
        assertEquals(TriangleRecord.LAYER_SOLID, mesh.recordFlags(0) and TriangleRecord.LAYER_MASK)
        assertEquals(TriangleRecord.LAYER_CUTOUT, mesh.recordFlags(2) and TriangleRecord.LAYER_MASK)
        assertTrue(mesh.hasCutout)
    }

    @Test
    fun nonParallelogramQuadSplitsIntoTwoRecords() {
        val trap = floatArrayOf(0f, 0f, 0f, 2f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f)
        val b = MeshBucketBuilder()
        b.addQuad(trap, unitUv, TriangleRecord.LAYER_SOLID)
        val mesh = b.build()
        assertEquals(0, mesh.opaqueQuadCount)
        assertEquals(2, mesh.opaqueTriCount)
        assertEquals(2, mesh.recordCount)
        assertTrue(mesh.recordOffset(0) != mesh.recordOffset(1))
    }

    @Test
    fun tracksWaterFlagAndTranslucentRouting() {
        val b = MeshBucketBuilder()
        b.addQuad(unitQuad, unitUv, TriangleRecord.LAYER_TRANSLUCENT, faceFlags = TriangleRecord.FLAG_WATER)
        val mesh = b.build()
        assertTrue(mesh.hasWater)
        assertEquals(0, mesh.opaqueTriCount)
        assertEquals(2, mesh.nonOpaqueTriCount)
        assertEquals(TriangleRecord.LAYER_TRANSLUCENT, mesh.recordFlags(0) and TriangleRecord.LAYER_MASK)
    }
}

package me.snowmii.lumina.engine.accel

import kotlin.test.Test
import kotlin.test.assertEquals

class AccelDebugBoundsTest {
    @Test
    fun triangleBoundsKeepFractionalPositionsAndSeparateSectionOrigin() {
        val blas = computeSectionDebugBounds(
            -2, 3, 1, 1,
            floatArrayOf(2.25f, 4.5f, 1f, 6.75f, 4.5f, 1f, 2.25f, 4.5f, 9f),
        )

        assertEquals(-32, blas.minBlockX)
        assertEquals(48, blas.minBlockY)
        assertEquals(16, blas.minBlockZ)
        val box = blas.geometryBounds
        assertEquals(-29.75, box.minX)
        assertEquals(52.5, box.minY)
        assertEquals(17.0, box.minZ)
        assertEquals(-25.25, box.maxX)
        assertEquals(52.5, box.maxY)
        assertEquals(25.0, box.maxZ)
    }

    @Test
    fun boundsIncludeModelOverhangsAndOnlySubmittedTriangles() {
        val blas = computeSectionDebugBounds(
            0, 0, 0, 2,
            floatArrayOf(
                -0.5f, 2f, 1f, 2f, 2f, 1f, 2f, 2f, 3f,
                15f, 8f, 1f, 16.5f, 8f, 1f, 15f, 8f, 3f,
                100f, 100f, 100f, 101f, 100f, 100f, 100f, 101f, 100f,
            ),
        )

        val box = blas.geometryBounds
        assertEquals(-0.5, box.minX)
        assertEquals(16.5, box.maxX)
        assertEquals(2.0, box.minY)
        assertEquals(8.0, box.maxY)
        assertEquals(1.0, box.minZ)
        assertEquals(3.0, box.maxZ)
    }

    @Test
    fun unavailableVerticesFallBackToSectionBounds() {
        val box = computeSectionDebugBounds(-1, 2, 0, 0).geometryBounds

        assertEquals(-16.0, box.minX)
        assertEquals(32.0, box.minY)
        assertEquals(0.0, box.minZ)
        assertEquals(0.0, box.maxX)
        assertEquals(48.0, box.maxY)
        assertEquals(16.0, box.maxZ)
    }
}

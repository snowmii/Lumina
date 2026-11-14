package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SceneAccelerationTest {
    @Test
    fun tlasCapacityGrowsWithResidentInstances() {
        assertEquals(64, tlasSlotCapacity(0))
        assertEquals(64, tlasSlotCapacity(64))
        assertEquals(128, tlasSlotCapacity(65))
        assertEquals(16_384, tlasSlotCapacity(12_000))
    }

    @Test
    fun accelerationMemoryScalesWithDeviceHeapAndLeavesHeadroom() {
        val gib = 1024L * 1024L * 1024L
        assertEquals(4 * gib / 3, accelerationArenaBudget(4 * gib))
        assertEquals(16 * gib / 3, accelerationArenaBudget(16 * gib))
        assertEquals(8 * gib, accelerationArenaBudget(48 * gib))
        assertTrue(accelerationArenaBudget(0L) >= 64L * 1024 * 1024)
    }

    @Test
    fun terrainGrowthLeavesRoomForRenderTargetsAtTheCurrentDriverBudget() {
        val gib = 1L shl 30
        assertEquals(gib / 2, terrainGrowthBytes(4 * gib, 3 * gib))
        assertEquals(gib / 2, terrainGrowthBytes(16 * gib, 14 * gib))
        assertEquals(0L, terrainGrowthBytes(16 * gib, 15 * gib))
        assertEquals(0L, terrainGrowthBytes(16 * gib, 17 * gib))
    }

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
    fun lateOldCompilerResultCannotReplaceNewerCapture() {
        assertTrue(supersedes(2L, 4, 1L, 5))
        assertTrue(supersedes(2L, 4, 2L, 4))
        assertFalse(supersedes(1L, 5, 2L, 4))
    }

    @Test
    fun unreachableResidentBlasIsCulledInsideRadius() {
        val camera = SectionPos.asLong(0, 0, 0)
        val underground = SectionPos.asLong(0, -1, 0)

        assertTrue(shouldCullSection(underground, 0, 0, 16, setOf(camera)))
        assertFalse(shouldCullSection(camera, 0, 0, 16, setOf(camera)))
    }

    @Test
    fun sectionGeometryUsesFixedOpaqueAndFallbackGeometries() {
        val prepared = prepareBlas(SectionAccelArrays(FloatArray(18), IntArray(TriangleRecord.UINTS * 2), 1, 1))
        assertEquals(2, prepared.geometryCounts.size)
        assertTrue(SceneAcceleration.MAX_SECTION_GEOMETRIES >= prepared.geometryCounts.size)
    }

}

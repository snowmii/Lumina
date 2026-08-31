package me.snowmii.lumina.engine

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import net.minecraft.client.renderer.chunk.ChunkSectionLayer

class SceneAccelerationTest {
    @Test
    fun fallbackBlasIsPreparedBeforeRenderUpload() {
        val vertices = FloatArray(18) { it.toFloat() }
        val prepared = prepareBlas(
            SectionAccelArrays(vertices, FloatArray(SceneAcceleration.NON_OPAQUE_ATTR_FLOATS * 2), 1, 1),
            SectionGeometry(emptyArray(), FloatArray(0)),
            emptyMap(),
        )

        assertContentEquals(vertices, prepared.vertices)
        assertContentEquals(intArrayOf(1, 1), prepared.geometryCounts)
        assertContentEquals(
            intArrayOf(SceneAcceleration.FALLBACK_PRIMITIVE_REF, SceneAcceleration.FALLBACK_PRIMITIVE_REF or 1),
            prepared.primitiveRefs,
        )
    }

    @Test
    fun lateOldCompilerResultCannotReplaceNewerCapture() {
        assertTrue(supersedes(2L, 4, 1L, 5))
        assertTrue(supersedes(2L, 4, 2L, 4))
        assertFalse(supersedes(1L, 5, 2L, 4))
    }

    @Test
    fun transientBuildSlicesUseTheirAllocatedOffset() {
        assertEquals(0x1200L, transientBuildDeviceAddress(0x1000L, 0x200L))
    }

    @Test
    fun onlySolidCanonicalOutputUsesOpaqueAccelerationGeometry() {
        assertTrue(canonicalLayerIsOpaque(ChunkSectionLayer.SOLID))
        assertFalse(canonicalLayerIsOpaque(ChunkSectionLayer.CUTOUT))
        assertFalse(canonicalLayerIsOpaque(ChunkSectionLayer.TRANSLUCENT))
    }

    @Test
    fun sectionGeometryNeverFallsBackToPerPlacementGeometries() {
        assertEquals(2, SceneAcceleration.MAX_SECTION_GEOMETRIES)
        assertFalse(shouldClusterCanonical(4096, 2))
        assertFalse(shouldClusterCanonical(4098, 0))
        assertFalse(shouldClusterCanonical(4097, 2))
        assertFalse(shouldClusterCanonical(4099, 0))
    }

    @Test
    fun geometrySlotsFollowAccelerationRadiusAndKeepHolesUntilReleased() {
        assertEquals(8, SceneAcceleration.MAX_BLAS_RETIREMENTS_PER_FRAME)
        assertEquals(27 + 24, geometrySlotCapacity(1))
        assertEquals(729 + 24, geometrySlotCapacity(4))

        val slots = GeometrySlots()
        slots.ensureCapacity(2)
        assertEquals(0, slots.acquire())
        assertEquals(1, slots.acquire())
        assertFailsWith<IllegalStateException> { slots.acquire() }
        slots.release(0)
        assertEquals(0, slots.acquire())
    }
}

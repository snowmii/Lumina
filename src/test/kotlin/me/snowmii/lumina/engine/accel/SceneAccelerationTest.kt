package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.SectionGeometry
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
    fun unreachableResidentBlasIsCulledInsideRadius() {
        val camera = SectionPos.asLong(0, 0, 0)
        val underground = SectionPos.asLong(0, -1, 0)

        assertTrue(shouldCullSection(underground, 0, 0, 0, 16, setOf(camera)))
        assertFalse(shouldCullSection(camera, 0, 0, 0, 16, setOf(camera)))
    }

    @Test
    fun transientBuildSlicesUseTheirAllocatedOffset() {
        assertEquals(0x1200L, transientBuildDeviceAddress(0x1000L, 0x200L))
    }

    @Test
    fun emptyUploadBatchDoesNotSealRing() {
        var seals = 0
        sealUploadsIfAny(0) { seals++ }
        assertEquals(0, seals)
        sealUploadsIfAny(1) { seals++ }
        assertEquals(1, seals)
    }

    @Test
    fun onlySolidCanonicalOutputUsesOpaqueAccelerationGeometry() {
        assertTrue(canonicalLayerIsOpaque(ChunkSectionLayer.SOLID))
        assertFalse(canonicalLayerIsOpaque(ChunkSectionLayer.CUTOUT))
        assertFalse(canonicalLayerIsOpaque(ChunkSectionLayer.TRANSLUCENT))
    }

    @Test
    fun sectionGeometryUsesFixedOpaqueAndFallbackGeometries() {
        assertEquals(2, SceneAcceleration.MAX_SECTION_GEOMETRIES)
    }

    @Test
    fun denseTablesUseInstanceOrderAndPowerOfTwoHashCapacity() {
        assertEquals(0, geometryTableIndex(0, 0))
        assertEquals(3, geometryTableIndex(1, 1))
        assertEquals(2, sectionHashCapacity(1))
        assertEquals(8, sectionHashCapacity(3))
    }
}

package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.SectionGeometry
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CaptureReuseTest {
    @Test
    fun directMaterialRecordsSurviveRecaptureAndEmptyReplacement() {
        HardwareRayScene().use { scene ->
            val pos = SectionPos.of(0, 0, 0)
            val epoch = GeometryStore.epoch()
            val vertices = FloatArray(PackedTriangles.FLOATS_PER_TRI).also {
                it[3] = 2f
                it[7] = 3f
                it[15] = 1f
            }
            fun capture(revision: Long, triangles: PackedTriangles) = SectionCapture(
                epoch, 0L, triangles,
                CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, revision),
            )
            scene.markCaptureStarted(pos.asLong(), 1)
            scene.capture(pos, capture(1, PackedTriangles(1, vertices, intArrayOf(PackedTriangles.META_OPAQUE))))
            val first = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
            kotlin.test.assertEquals(1, first.prepared.triangleCount)
            kotlin.test.assertEquals(1f, Float.fromBits(first.accel.attrs[7]))
            scene.releaseCpuAfterAccel(listOf(SectionAccelBuild(pos.asLong(), first.revision, epoch)))
            scene.requestRecapture(listOf(pos.asLong()))
            val recreated = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
            kotlin.test.assertContentEquals(first.accel.attrs, recreated.accel.attrs)
            kotlin.test.assertEquals(first.cost, recreated.cost)
            scene.markCaptureStarted(pos.asLong(), 2)
            scene.capture(pos, capture(2, PackedTriangles.EMPTY))
            kotlin.test.assertEquals(0, assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong())).prepared.triangleCount)
        }
    }


    @Test
    fun unchangedRecaptureReusesBuildAndOlderCaptureCannotReplaceIt() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(0, 0, 0)
        val epoch = GeometryStore.epoch()
        fun capture(revision: Long, connectivity: Long = 0L) = SectionCapture(
            epoch, connectivity, PackedTriangles.EMPTY,
            CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, revision),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture(1))
        val first = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
        // Raster recreation can request compilation without changing the ray geometry.
        scene.markUncompiled(pos.asLong())
        scene.markCaptureStarted(pos.asLong(), 2)
        scene.capture(pos, capture(2))
        assertSame(first, scene.buildScheduler.getPendingBuild(pos.asLong()))
        scene.markCaptureStarted(pos.asLong(), 4)
        scene.capture(pos, capture(3, 1L))
        assertSame(first, scene.buildScheduler.getPendingBuild(pos.asLong()))
        scene.capture(pos, capture(4, 1L))
        assertTrue(assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong())).revision > first.revision)
        scene.close()
    }

    @Test
    fun sectionsWithinCacheRadiusAreRetainedOutsideKeepRadius() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(-4, 0, 0)
        val epoch = GeometryStore.epoch()
        fun capture(revision: Long) = SectionCapture(
            epoch, 0L, PackedTriangles.EMPTY,
            CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, revision),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture(1))
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        // Camera moves to X=2: section (-4, 0, 0) has distance 6 from camera.
        // It is outside keepRadius (4), but inside cacheRadius (8).
        scene.evictOutsideKeepRange(2, 0, 8)
        // Verify section is not evicted and CPU snapshot is preserved for build scheduler
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        // Camera moves to X=10: distance 14 is outside cacheRadius (8).
        scene.evictOutsideKeepRange(10, 0, 8)
        // Verify section is evicted from build scheduler
        kotlin.test.assertNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
        scene.close()
    }

    @Test
    fun retiredSectionReoffersBuildDirectlyFromCachedGeometryWithoutMinecraftRecapture() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(1, 0, 0)
        val epoch = GeometryStore.epoch()
        // Create capture with actual fallback geometry so triangleCount > 0
        val packed = PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI) { index ->
            when (index) {
                0 -> 0f; 1 -> 0f; 2 -> 0f
                3 -> 1f; 4 -> 0f; 5 -> 0f
                6 -> 0f; 7 -> 1f; 8 -> 0f
                else -> 0f
            }
        }, intArrayOf(PackedTriangles.META_OPAQUE))
        val capture = SectionCapture(
            epoch, 0L, packed,
            CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, 1),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture)
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        // Acknowledge build to simulate GPU residency
        scene.buildScheduler.acknowledgeBuilds(listOf(SectionAccelBuild(pos.asLong(), 1, epoch)))

        // Simulate GPU retirement (e.g. moving out of transient budget or keep radius)
        scene.requestRecapture(listOf(pos.asLong()))

        // BuildScheduler should immediately have a re-offered pending build directly from cached geometry
        val reoffered = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
        assertTrue(reoffered.prepared.triangleCount > 0)
        scene.close()
    }

    @Test
    fun releaseCpuAfterAccelFreesSelectedBuildWhilePreservingRecapture() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(2, 0, 0)
        val epoch = GeometryStore.epoch()
        val packed = PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI) { index ->
            when (index) {
                0 -> 0f; 1 -> 0f; 2 -> 0f
                3 -> 1f; 4 -> 0f; 5 -> 0f
                6 -> 0f; 7 -> 1f; 8 -> 0f
                else -> 0f
            }
        }, intArrayOf(PackedTriangles.META_OPAQUE))
        val capture = SectionCapture(
            epoch, 0L, packed,
            CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, 1),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture)
        val pending = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        // Acknowledge build upload via releaseCpuAfterAccel
        scene.releaseCpuAfterAccel(listOf(SectionAccelBuild(pos.asLong(), pending.revision, epoch)))

        // Section's pending build is acknowledged
        kotlin.test.assertNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        // Request recapture: should re-create packet on demand without retaining duplicate build packet
        scene.requestRecapture(listOf(pos.asLong()))
        val reoffered = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
        assertTrue(reoffered.prepared.triangleCount == 1)
        scene.close()
    }
}

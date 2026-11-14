package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CaptureReuseTest {
    @Test
    fun triangleOverlayReusesMatchingPacketsAndCapturesColdVerticesWithoutPublishingAnotherBuild() {
        HardwareRayScene().use { scene ->
            val pos = SectionPos.of(0, 0, 0)
            val key = pos.asLong()
            val epoch = GeometryStore.epoch()
            val capture = opaqueCapture(epoch, 1)
            scene.capture(pos, capture)
            val packet = assertNotNull(scene.buildScheduler.getPendingBuild(key))
            val signature = assertNotNull(packet.terrainSignature)
            assertSame(packet.prepared.vertices, scene.debugVertices(key, signature))
            val cold = SectionPos.of(1, 0, 0)
            assertNull(scene.debugVertices(cold.asLong(), signature))
            scene.capture(cold, capture)
            val coldPacket = assertNotNull(scene.buildScheduler.getPendingBuild(cold.asLong()))
            assertSame(coldPacket.prepared.vertices, scene.debugVertices(cold.asLong(), signature))
            scene.capture(cold, opaqueCapture(epoch, 2))
            assertSame(coldPacket, scene.buildScheduler.getPendingBuild(cold.asLong()))
        }
    }

    @Test
    fun sectionSignatureIgnoresTheWorkerArraysUnusedTail() {
        val exact = opaqueCapture(GeometryStore.epoch(), 1).fallback
        val borrowed = PackedTriangles(exact.count, exact.posUvLight + floatArrayOf(7f), exact.meta + intArrayOf(42))
        assertEquals(packedTrianglesSignature(exact), packedTrianglesSignature(borrowed))
    }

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
                CanonicalCapture(epoch, revision),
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
            CanonicalCapture(epoch, revision),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture(1))
        val first = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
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
            CanonicalCapture(epoch, revision),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture(1))
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        scene.evictOutsideKeepRange(2, 0, 8)
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        scene.evictOutsideKeepRange(10, 0, 8)
        kotlin.test.assertNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
        scene.close()
    }

    @Test
    fun retiredSectionReoffersBuildDirectlyFromCachedGeometryWithoutMinecraftRecapture() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(1, 0, 0)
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
            CanonicalCapture(epoch, 1),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture)
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        scene.buildScheduler.acknowledgeBuilds(listOf(SectionAccelBuild(pos.asLong(), 1, epoch)))

        scene.requestRecapture(listOf(pos.asLong()))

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
            CanonicalCapture(epoch, 1),
        )
        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture)
        val pending = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        scene.releaseCpuAfterAccel(listOf(SectionAccelBuild(pos.asLong(), pending.revision, epoch)))

        kotlin.test.assertNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        scene.requestRecapture(listOf(pos.asLong()))
        val reoffered = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
        assertTrue(reoffered.prepared.triangleCount == 1)
        scene.close()
    }

    @Test
    fun pendingCpuLimitDefersGeometryAndUnreachableWorkMakesRoomForItsRecapture() {
        HardwareRayScene(pendingCpuLimit = 200, warmCpuLimit = 0).use { scene ->
            val far = SectionPos.of(8, 0, 0)
            val near = SectionPos.of(0, 0, 0)
            val epoch = GeometryStore.epoch()

            scene.capture(far, opaqueCapture(epoch, 1))
            assertNotNull(scene.buildScheduler.getPendingBuild(far.asLong()))
            scene.capture(near, opaqueCapture(epoch, 2))
            assertNull(scene.buildScheduler.getPendingBuild(near.asLong()))

            scene.maintainCpuBuilds(0, 0, 4, reachable = null)
            assertNull(scene.buildScheduler.getPendingBuild(far.asLong()))
            scene.capture(near, opaqueCapture(epoch, 3))
            assertNotNull(scene.buildScheduler.getPendingBuild(near.asLong()))
        }
    }

    @Test
    fun coldResidentCanRebuildAfterRetirementWithoutChangingItsContent() {
        HardwareRayScene(warmCpuLimit = 0).use { scene ->
            val pos = SectionPos.of(0, 0, 0)
            val key = pos.asLong()
            val epoch = GeometryStore.epoch()
            scene.capture(pos, opaqueCapture(epoch, 1))
            val first = assertNotNull(scene.buildScheduler.getPendingBuild(key))
            scene.releaseCpuAfterAccel(listOf(SectionAccelBuild(key, first.revision, epoch)))

            scene.capture(pos, opaqueCapture(epoch, 2))
            assertNull(scene.buildScheduler.getPendingBuild(key))
            scene.requestRecapture(listOf(key))
            assertNull(scene.buildScheduler.getPendingBuild(key))
            scene.capture(pos, opaqueCapture(epoch, 3))
            assertTrue(assertNotNull(scene.buildScheduler.getPendingBuild(key)).revision > first.revision)
        }
    }

    private fun opaqueCapture(epoch: Long, sourceRevision: Long): SectionCapture {
        val vertices = FloatArray(PackedTriangles.FLOATS_PER_TRI).also {
            it[3] = 1f
            it[7] = 1f
        }
        return SectionCapture(
            epoch, 0L, PackedTriangles(1, vertices, intArrayOf(PackedTriangles.META_OPAQUE)),
            CanonicalCapture(epoch, sourceRevision),
        )
    }
}

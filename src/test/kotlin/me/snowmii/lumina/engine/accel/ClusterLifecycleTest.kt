package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ClusterLifecycleTest {
    private fun capture(scene: HardwareRayScene, x: Int, revision: Long, opaque: Boolean = true) {
        val vertices = FloatArray(PackedTriangles.FLOATS_PER_TRI)
        vertices[0] = 1f
        vertices[4] = 1f
        vertices[8] = 1f
        val meta = if (opaque) PackedTriangles.META_OPAQUE else PackedTriangles.META_TRANSLUCENT
        val epoch = GeometryStore.epoch()
        scene.capture(SectionPos.of(x, 0, 0), SectionCapture(
            epoch, 0L,
            PackedTriangles(1, vertices, intArrayOf(meta)),
            CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, revision),
        ))
    }

    @Test
    fun rasterResetRetainsGeometryUntilReplacementForThatSectionOnly() {
        HardwareRayScene().use { scene ->
            capture(scene, 0, 1)
            capture(scene, 1, 100)
            val first = assertNotNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(0, 0, 0)))
            val neighbor = assertNotNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(1, 0, 0)))
            scene.markUncompiled(SectionPos.asLong(1, 0, 0))
            assertSame(neighbor, scene.buildScheduler.getPendingBuild(SectionPos.asLong(1, 0, 0)))
            assertSame(first, scene.buildScheduler.getPendingBuild(SectionPos.asLong(0, 0, 0)))
            // An old worker finishing after reset cannot replace the preserved snapshot.
            capture(scene, 1, 101)
            assertSame(neighbor, scene.buildScheduler.getPendingBuild(SectionPos.asLong(1, 0, 0)))
            scene.markCaptureStarted(SectionPos.asLong(1, 0, 0), 102)
            capture(scene, 1, 102, opaque = false)
            val replacement = assertNotNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(1, 0, 0)))
            assertTrue(replacement.revision > neighbor.revision)
            assertEquals(1, replacement.prepared.triangleCount)
            scene.markUncompiled(SectionPos.asLong(0, 0, 0))
            assertSame(first, scene.buildScheduler.getPendingBuild(SectionPos.asLong(0, 0, 0)))
            // A completed empty mesh is authoritative and must still remove old terrain.
            scene.markCaptureStarted(SectionPos.asLong(0, 0, 0), 103)
            scene.capture(SectionPos.of(0, 0, 0),
                me.snowmii.lumina.engine.geometry.emptySectionCapture(GeometryStore.epoch(), 103))
            val empty = assertNotNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(0, 0, 0)))
            assertTrue(empty.revision > first.revision)
            assertEquals(0, empty.prepared.triangleCount)
        }
    }

    @Test
    fun sectionPacketKeepsOpaquePrefixAndAttributesAligned() {
        HardwareRayScene().use { scene ->
            val stride = PackedTriangles.FLOATS_PER_TRI
            val vertices = FloatArray(stride * 2)
            vertices[0] = 1f
            vertices[4] = 1f
            vertices[8] = 1f
            vertices[stride] = 2f
            vertices[stride + 4] = 2f
            vertices[stride + 8] = 2f
            val epoch = GeometryStore.epoch()
            scene.capture(SectionPos.of(0, 0, 0), SectionCapture(
                epoch, 0L,
                PackedTriangles(
                    2,
                    vertices,
                    intArrayOf(PackedTriangles.META_OPAQUE, PackedTriangles.META_TRANSLUCENT),
                ),
                CanonicalCapture.EMPTY.copy(epoch = epoch, sourceRevision = 1),
            ))
            val packet = assertNotNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(0, 0, 0)))
            assertEquals(1, packet.accel.opaqueTriCount)
            assertEquals(1, packet.accel.nonOpaqueTriCount)
            assertEquals(1f, packet.accel.vertices[0])
            assertEquals(2f, packet.accel.vertices[9])
            assertEquals(TriangleRecord.LAYER_SOLID, packet.accel.attrs[6] and TriangleRecord.LAYER_MASK)
            assertEquals(
                TriangleRecord.LAYER_TRANSLUCENT,
                packet.accel.attrs[TriangleRecord.UINTS + 6] and TriangleRecord.LAYER_MASK,
            )
            assertContentEquals(intArrayOf(1, 1), packet.prepared.geometryCounts)
            assertContentEquals(packet.accel.vertices, packet.prepared.vertices)
            assertEquals(2, packet.prepared.triangleCount)
        }
    }

    @Test
    fun partialEvictionRetiresOnlyOutOfRangeSections() {
        HardwareRayScene().use { scene ->
            capture(scene, 0, 100)
            capture(scene, 1, 1)
            val kept = assertNotNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(1, 0, 0)))
            scene.evictOutsideKeepRange(2, 0, 1)
            assertNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(0, 0, 0)))
            assertSame(kept, scene.buildScheduler.getPendingBuild(SectionPos.asLong(1, 0, 0)))
            val scheduled = scene.buildScheduler.schedule(
                2, 0, 0, 32, null, setOf(SectionPos.asLong(0, 0, 0)), { _, _ -> false },
                Long.MAX_VALUE, GeometryStore.epoch(),
            )
            assertEquals(listOf(SectionPos.asLong(0, 0, 0)), scheduled.retires)
        }
    }

    @Test
    fun completeEvictionRetiresSectionWithoutTouchingNeighborBuild() {
        HardwareRayScene().use { scene ->
            capture(scene, 1, 1)
            capture(scene, 3, 2)
            val keptKey = SectionPos.asLong(3, 0, 0)
            val kept = assertNotNull(scene.buildScheduler.getPendingBuild(keptKey))
            scene.evictOutsideKeepRange(3, 0, 0)
            assertNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(1, 0, 0)))
            assertSame(kept, scene.buildScheduler.getPendingBuild(keptKey))
            val scheduled = scene.buildScheduler.schedule(
                3, 0, 0, 32, null, setOf(SectionPos.asLong(1, 0, 0)), { _, _ -> false },
                Long.MAX_VALUE, GeometryStore.epoch(),
            )
            assertEquals(listOf(SectionPos.asLong(1, 0, 0)), scheduled.retires)
        }
    }

    @Test
    fun retirementReusesCpuCaptureAndDoesNotEraseNewerPacket() {
        HardwareRayScene().use { scene ->
            capture(scene, 0, 1)
            val key = SectionPos.asLong(0, 0, 0)
            val first = assertNotNull(scene.buildScheduler.getPendingBuild(key))
            val built = SectionAccelBuild(first.key, first.revision, first.epoch)
            scene.releaseCpuAfterAccel(listOf(built))
            assertNull(scene.buildScheduler.getPendingBuild(key))
            scene.requestRecapture(listOf(key))
            val recaptured = assertNotNull(scene.buildScheduler.getPendingBuild(key))
            assertEquals(1, recaptured.prepared.triangleCount)

            // Same section, different mesh content — forces a newer BLAS packet.
            val vertices = FloatArray(PackedTriangles.FLOATS_PER_TRI)
            vertices[0] = 3f
            vertices[4] = 3f
            vertices[8] = 3f
            val epoch = GeometryStore.epoch()
            scene.capture(SectionPos.of(0, 0, 0), SectionCapture(
                epoch, 0L,
                PackedTriangles(1, vertices, intArrayOf(PackedTriangles.META_OPAQUE)),
                CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, 2),
            ))
            val newer = assertNotNull(scene.buildScheduler.getPendingBuild(key))
            assertTrue(newer.revision > recaptured.revision)
            scene.releaseCpuAfterAccel(listOf(built))
            scene.requestRecapture(listOf(key))
            assertSame(newer, scene.buildScheduler.getPendingBuild(key))
            assertEquals(1, newer.prepared.triangleCount)
            assertEquals(3f, newer.prepared.vertices[0])
        }
    }
}

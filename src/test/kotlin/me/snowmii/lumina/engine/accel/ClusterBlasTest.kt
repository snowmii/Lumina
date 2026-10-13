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

class ClusterBlasTest {

    @Test
    fun eachSectionPublishesItsOwnBlasPacket() {
        val scene = HardwareRayScene()
        val epoch = GeometryStore.epoch()

        val pos0 = SectionPos.of(0, 0, 0)
        val pos1 = SectionPos.of(1, 2, 0)

        fun oneTri(x: Float, y: Float, z: Float, revision: Long): SectionCapture {
            val posUvLight = FloatArray(PackedTriangles.FLOATS_PER_TRI)
            posUvLight[0] = x; posUvLight[1] = y; posUvLight[2] = z
            posUvLight[3] = x + 1f; posUvLight[4] = y; posUvLight[5] = z
            posUvLight[6] = x; posUvLight[7] = y + 1f; posUvLight[8] = z
            return SectionCapture(
                epoch,
                0L,
                PackedTriangles(1, posUvLight, intArrayOf(PackedTriangles.META_OPAQUE)),
                CanonicalCapture.EMPTY.copy(epoch = epoch, sourceRevision = revision),
            )
        }

        scene.markCaptureStarted(pos0.asLong(), 1)
        scene.capture(pos0, oneTri(2f, 3f, 4f, 1))

        scene.markCaptureStarted(pos1.asLong(), 2)
        scene.capture(pos1, oneTri(5f, 6f, 7f, 2))

        val packet0 = assertNotNull(scene.buildScheduler.getPendingBuild(pos0.asLong()))
        val packet1 = assertNotNull(scene.buildScheduler.getPendingBuild(pos1.asLong()))

        assertEquals(0, packet0.sectionX)
        assertEquals(0, packet0.sectionY)
        assertEquals(0, packet0.sectionZ)
        assertEquals(1, packet1.sectionX)
        assertEquals(2, packet1.sectionY)
        assertEquals(0, packet1.sectionZ)

        assertEquals(1, packet0.accel.opaqueTriCount)
        assertEquals(1, packet1.accel.opaqueTriCount)

        assertEquals(2f, packet0.accel.vertices[0])
        assertEquals(3f, packet0.accel.vertices[1])
        assertEquals(4f, packet0.accel.vertices[2])
        assertEquals(5f, packet1.accel.vertices[0])
        assertEquals(6f, packet1.accel.vertices[1])
        assertEquals(7f, packet1.accel.vertices[2])

        scene.close()
    }

    @Test
    fun sectionLocalVerticesAreNotOffsetByNeighborSections() {
        val scene = HardwareRayScene()
        val epoch = GeometryStore.epoch()
        val pos = SectionPos.of(1, 0, 2)

        val posUvLight = FloatArray(PackedTriangles.FLOATS_PER_TRI)
        posUvLight[0] = 1f; posUvLight[1] = 2f; posUvLight[2] = 3f
        posUvLight[3] = 4f; posUvLight[4] = 5f; posUvLight[5] = 6f
        posUvLight[6] = 7f; posUvLight[7] = 8f; posUvLight[8] = 9f
        val capture = SectionCapture(
            epoch,
            0L,
            PackedTriangles(1, posUvLight, intArrayOf(PackedTriangles.META_OPAQUE)),
            CanonicalCapture.EMPTY.copy(epoch = epoch, sourceRevision = 1),
        )

        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture)

        val packet = assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))
        assertNull(scene.buildScheduler.getPendingBuild(SectionPos.asLong(0, 0, 0)))

        assertEquals(1, packet.accel.opaqueTriCount)
        assertEquals(0, packet.accel.nonOpaqueTriCount)
        val verts = packet.accel.vertices
        assertEquals(9, verts.size)
        assertEquals(1f, verts[0])
        assertEquals(2f, verts[1])
        assertEquals(3f, verts[2])
        assertEquals(4f, verts[3])
        assertEquals(5f, verts[4])
        assertEquals(6f, verts[5])
        assertEquals(7f, verts[6])
        assertEquals(8f, verts[7])
        assertEquals(9f, verts[8])

        scene.close()
    }
}

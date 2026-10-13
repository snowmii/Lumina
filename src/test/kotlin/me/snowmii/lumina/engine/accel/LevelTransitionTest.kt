package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.SectionGeometry
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LevelTransitionTest {

    @Test
    fun levelChangeClearsOldSectionsAndSetsInvalidate() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(0, 0, 0)
        val epoch = GeometryStore.epoch()
        val capture = SectionCapture(
            epoch, 0L, PackedTriangles.EMPTY,
            CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, 1),
        )

        scene.markCaptureStarted(pos.asLong(), 1)
        scene.capture(pos, capture)
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()))

        // Simulate level change (e.g. world swap or dimension transition)
        scene.onLevelChange(null)

        assertTrue(scene.consumeInvalidate(), "Scene should request GPU invalidation on level change")
        assertFalse(scene.consumeInvalidate(), "Invalidate should be consumed")
        assertNull(scene.buildScheduler.getPendingBuild(pos.asLong()), "Pending builds should be cleared")

        // New captures after level change are accepted
        val newCapture = SectionCapture(
            epoch, 0L, PackedTriangles.EMPTY,
            CanonicalCapture(SectionGeometry.EMPTY, emptySet(), epoch, 2),
        )
        scene.markCaptureStarted(pos.asLong(), 2)
        scene.capture(pos, newCapture)
        assertNotNull(scene.buildScheduler.getPendingBuild(pos.asLong()), "New captures after level change should be accepted")

        scene.close()
    }
}

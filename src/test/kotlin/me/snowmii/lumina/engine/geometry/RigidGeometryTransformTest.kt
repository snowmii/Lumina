package me.snowmii.lumina.engine.geometry

import org.joml.Matrix4f
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.math.abs

class RigidGeometryTransformTest {
    @Test fun translationRotationAndReflectionRecoverTheSameLocalMesh() {
        val local = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val pose = Matrix4f().translate(25.125f, -2f, 3f).rotateY(0.71f).scale(-1f, 1f, 1f)
        val captured = local.copyOf()
        for (offset in captured.indices step 3) {
            val point = pose.transformPosition(Vector3f(local[offset], local[offset + 1], local[offset + 2]))
            captured[offset] = point.x
            captured[offset + 1] = point.y
            captured[offset + 2] = point.z
        }
        normalizeRigidPositions(captured, Matrix4f(pose).invert())
        local.indices.forEach { assertTrue(abs(local[it] - captured[it]) < 0.00001f) }
    }

    @Test fun sectionSubtractionPreservesFractionsAtFarWorldCoordinates() {
        val pose = Matrix4f().translation(0.125f, 0.25f, -0.375f)
        val transform = rigidSectionTransform(pose, 30_000_000.125, 64.5, -30_000_000.0,
            1_875_000, 4, -1_875_000)
        assertEquals(0.25f, transform[3])
        assertEquals(0.75f, transform[7])
        assertEquals(-0.375f, transform[11])
        assertEquals(1f, transform[0])
        assertEquals(1f, transform[5])
        assertEquals(1f, transform[10])
    }
}

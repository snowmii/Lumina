package me.snowmii.lumina.engine.geometry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class RigidGeometryCacheTest {
    @Test fun liveBuilderReusePreservesSnapshotsAcrossClearAndMutation() {
        val cache = RigidGeometryCache()
        val builder = PackedTrianglesBuilder(128)
        fun append(x: Float) {
            builder.appendTri(floatArrayOf(x, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f),
                floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), FloatArray(9) { 1f },
                0, 1, 2, false, false, 0f, 255, true)
        }
        append(0f)
        val first = cache.resolve("capture", builder, 1, positionTolerance = 0f)
        assertSame(first, cache.resolve("capture", builder, 1, positionTolerance = 0f))
        builder.clear()
        append(0f)
        assertSame(first, cache.resolve("capture", builder, 1, positionTolerance = 0f))
        builder.clear()
        append(0.00005f)
        val changed = cache.resolve("capture", builder, 1, positionTolerance = 0f)
        assertNotEquals(first.revision, changed.revision)
        assertEquals(0f, first.triangles.posUvLight[0])
        assertEquals(0.00005f, changed.triangles.posUvLight[0])
        assertNotEquals(changed.key, cache.resolve("capture", builder, 2).key)
    }

    private fun triangle(
        x: Float = 0f,
        color: Float = 1f,
        uOffset: Float = 0f,
    ): PackedTriangles = PackedTrianglesBuilder(1).apply {
        appendTri(floatArrayOf(x, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f),
            floatArrayOf(uOffset, 0f, 1f + uOffset, 0f, uOffset, 1f), FloatArray(9) { color },
            0, 1, 2, false, false, 0f, 255, true)
    }.buildHw()

    @Test fun unchangedLocalGeometryRetainsBuildRevisionAndPayload() {
        val cache = RigidGeometryCache()
        val first = cache.resolve("arrow", triangle(), 1)
        val inversePoseRoundoff = cache.resolve("arrow", triangle(0.00005f), 1)
        assertSame(first, inversePoseRoundoff)
        assertSame(first.triangles, inversePoseRoundoff.triangles)
        val deformed = cache.resolve("arrow", triangle(0.001f), 1)
        assertEquals(first.key, deformed.key)
        assertNotEquals(first.revision, deformed.revision)
    }

    @Test fun materialAndEpochChangesCannotReusePreviousBuild() {
        val cache = RigidGeometryCache()
        val first = cache.resolve("cart", triangle(), 1)
        val recolored = cache.resolve("cart", triangle(color = 0.5f), 1)
        assertNotEquals(first.revision, recolored.revision)
        val remappedUv = cache.resolve("cart", triangle(color = 0.5f, uOffset = 0.25f), 1)
        assertNotEquals(recolored.revision, remappedUv.revision)
        val reloaded = cache.resolve("cart", triangle(color = 0.5f, uOffset = 0.25f), 2)
        assertNotEquals(remappedUv.key, reloaded.key)
        assertNotEquals(remappedUv.revision, reloaded.revision)
    }

    @Test fun sectionLocalCaptureRequiresExactPositions() {
        val cache = RigidGeometryCache()
        val first = cache.resolve("deforming", triangle(), 1, positionTolerance = 0f)
        assertSame(first, cache.resolve("deforming", triangle(), 1, positionTolerance = 0f))
        val moved = cache.resolve("deforming", triangle(0.00005f), 1, positionTolerance = 0f)
        assertEquals(first.key, moved.key)
        assertNotEquals(first.revision, moved.revision)
    }

    @Test fun boundedCacheEvictsLeastRecentlyUsedAndOversizedPayloads() {
        val cache = RigidGeometryCache(maxEntries = 2)
        val first = cache.resolve("first", triangle(), 1)
        cache.resolve("second", triangle(), 1)
        assertSame(first, cache.resolve("first", triangle(), 1))
        val second = cache.resolve("second", triangle(), 1)
        cache.resolve("third", triangle(), 1)
        assertNotEquals(first.key, cache.resolve("first", triangle(), 1).key)
        assertNotEquals(second.key, cache.resolve("second", triangle(), 1).key)
        val noRetention = RigidGeometryCache(maxBytes = 0)
        assertNotEquals(noRetention.resolve("large", triangle(), 1).key,
            noRetention.resolve("large", triangle(), 1).key)
    }
}

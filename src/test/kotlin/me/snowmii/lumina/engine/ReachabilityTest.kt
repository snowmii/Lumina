package me.snowmii.lumina.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import java.util.concurrent.Executor

class ReachabilityTest {
    private val open = (1L shl (Direction.entries.size * Direction.entries.size)) - 1L

    @Test
    fun unknownConnectivityStaysOpen() {
        val reachable = reachableSectionKeys(0, 0, 0, 1) { null }

        assertEquals(27, reachable.size)
    }

    @Test
    fun cameraAirFacesComeFromItsLocalConnectedVolume() {
        val cells = ByteArray(16 * 16 * 16) { 1 }
        val x = 8
        val y = 8
        val z = 8
        fun index(px: Int, py: Int, pz: Int) = px + py * 16 + pz * 256
        cells[index(x, y, z)] = 0

        assertEquals(0, cameraAirFaceMask(cells, x, y, z))
        for (py in y..15) cells[index(x, py, z)] = 0
        assertEquals(1 shl Direction.UP.ordinal, cameraAirFaceMask(cells, x, y, z))
    }

    @Test
    fun sealedCameraAirVolumeDoesNotEscapeItsSection() {
        val camera = SectionPos.asLong(0, 0, 0)
        val reachable = reachableSectionKeys(0, 0, 0, 2, cameraExitMask = 0) { open }

        assertEquals(setOf(camera), reachable)
    }

    @Test
    fun sealedNeighborsRemainAsFirstHitShell() {
        val camera = SectionPos.asLong(0, 0, 0)
        val reachable = reachableSectionKeys(0, 0, 0, 2) { key -> if (key == camera) open else 0L }

        assertEquals(7, reachable.size)
        for (direction in Direction.entries) {
            assertTrue(SectionPos.asLong(direction.stepX, direction.stepY, direction.stepZ) in reachable)
        }
    }

    @Test
    fun largeUnknownOpenRadiusAvoidsPerFaceStateExplosion() {
        var connectivityQueries = 0
        val elapsed = measureTime {
            val reachable = reachableSectionKeys(0, 0, 0, 16) {
                connectivityQueries++
                null
            }
            assertEquals(33 * 33 * 33, reachable.size)
        }

        assertTrue(connectivityQueries <= 33 * 33 * 33)
        assertTrue(elapsed.inWholeMilliseconds < 100, "radius-16 reachability took $elapsed")
    }

    @Test
    fun reachabilityCacheRecomputesOnlyForItsInputs() {
        val cache = ReachabilityCache(Executor { it.run() })
        var computations = 0
        fun get(camera: Long = 1L, cell: Int = 0, radius: Int = 16, revision: Long = 1L) =
            cache.getOrSchedule(camera, cell, radius, revision) { computations++; setOf(camera) }
        fun publish(camera: Long = 1L, cell: Int = 0, radius: Int = 16, revision: Long = 1L) {
            assertNull(get(camera, cell, radius, revision))
            assertEquals(setOf(camera), get(camera, cell, radius, revision))
        }

        publish()
        assertEquals(setOf(1L), get())
        publish(cell = 1)
        publish(camera = 2L, cell = 1)
        publish(camera = 2L, cell = 1, radius = 15)
        publish(camera = 2L, cell = 1, radius = 15, revision = 2L)
        assertEquals(5, computations)
    }

    @Test
    fun traversalKeepsIncomingFaceState() {
        val camera = SectionPos.asLong(0, 0, 0)
        val east = SectionPos.asLong(1, 0, 0)
        val east2 = SectionPos.asLong(2, 0, 0)
        val westToEast = 1L shl (Direction.WEST.ordinal * Direction.entries.size + Direction.EAST.ordinal)
        val reachable = reachableSectionKeys(0, 0, 0, 3) { key ->
            when (key) {
                camera -> open
                east -> westToEast
                else -> 0L
            }
        }

        assertTrue(east2 in reachable)
        assertEquals(8, reachable.size)
    }
}

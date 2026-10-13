package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.streaming.EnteringColumnScan
import me.snowmii.lumina.engine.accel.streaming.scanEnteringColumns
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnteringColumnScanTest {
    @Test
    fun unfinishedEnteringWorkSurvivesAdjacentMovesAndSettles() {
        val scan = EnteringColumnScan()
        val expected = LinkedHashSet<Pair<Int, Int>>()
        var x = -5
        var z = -7
        val radius = 4
        for ((dx, dz) in listOf(1 to 1, 1 to 0, 0 to -1, -1 to 0)) {
            val nextX = x + dx
            val nextZ = z + dz
            expected.removeIf { abs(it.first - nextX) > radius || abs(it.second - nextZ) > radius }
            scanEnteringColumns(x, z, nextX, nextZ, radius) { sx, sz -> expected.add(sx to sz) }
            scan.move(x, z, nextX, nextZ, radius)
            val emitted = ArrayList<Pair<Int, Int>>()
            scan.drain(2) { sx, sz -> emitted.add(sx to sz) }
            assertEquals(expected.take(2), emitted)
            expected.removeAll(emitted.toSet())
            x = nextX
            z = nextZ
        }
        assertFalse(scan.isEmpty)
        val rest = ArrayList<Pair<Int, Int>>()
        while (!scan.isEmpty) scan.drain(4) { sx, sz -> rest.add(sx to sz) }
        assertEquals(expected.toList(), rest)
        scan.move(x, z, x + 1, z, radius)
        scan.clear()
        assertTrue(scan.isEmpty)
    }

    @Test
    fun sustainedMovesKeepBacklogInsideCurrentHorizon() {
        val radius = 32
        val scan = EnteringColumnScan()
        repeat(1_000) { step ->
            scan.move(step, -step, step + 1, -step - 1, radius)
            scan.drain(1) { x, z ->
                assertTrue(abs(x - step - 1) <= radius)
                assertTrue(abs(z + step + 1) <= radius)
            }
        }
        val rest = ArrayList<Pair<Int, Int>>()
        scan.drain(Int.MAX_VALUE) { x, z -> rest.add(x to z) }
        assertTrue(rest.size <= (2 * radius + 1) * (2 * radius + 1))
        assertEquals(rest.size, rest.toSet().size)
        assertTrue(rest.all { abs(it.first - 1_000) <= radius && abs(it.second + 1_000) <= radius })
        assertTrue(scan.isEmpty)
    }
}

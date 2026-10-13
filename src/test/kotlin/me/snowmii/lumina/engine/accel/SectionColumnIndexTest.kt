package me.snowmii.lumina.engine.accel

import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SectionColumnIndexTest {
    @Test
    fun evictionMatchesFullScanThroughDiagonalMovesTeleportsAndRadiusChanges() {
        val index = SectionColumnIndex()
        val remaining = HashSet<Long>()
        for (x in -9..9) for (z in -9..9) for (y in -4..19) {
            val key = SectionPos.asLong(x, y, z)
            index.add(key)
            index.add(key) // Replacements and repeated starts must not duplicate eviction.
            remaining.add(key)
        }
        for ((x, z, radius) in listOf(Triple(-1, -1, 8), Triple(0, 0, 7), Triple(4, -3, 5), Triple(100, -100, 1))) {
            val expected = remaining.filterTo(HashSet()) {
                kotlin.math.abs(SectionPos.x(it) - x) > radius || kotlin.math.abs(SectionPos.z(it) - z) > radius
            }
            val evicted = ArrayList<Long>()
            index.evict(x, z, radius, evicted::add)
            assertEquals(expected, evicted.toSet())
            assertEquals(expected.size, evicted.size)
            remaining.removeAll(expected)
        }
        assertTrue(remaining.isEmpty())
        val key = SectionPos.asLong(-100, -4, -100)
        index.add(key)
        index.clear()
        index.evict(0, 0, 0) { error("Cleared index retained $it") }
    }
}

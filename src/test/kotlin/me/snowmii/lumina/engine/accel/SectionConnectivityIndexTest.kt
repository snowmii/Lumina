package me.snowmii.lumina.engine.accel

import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class SectionConnectivityIndexTest {

    private fun domain(minX: Int = 0, minZ: Int = 0, radius: Int = 2) =
        LoadedSectionDomain(minX + radius, minZ + radius, radius, -1..1, { _, _ -> true })

    @Test
    fun symmetrizationLinksOppositeDirectionsOnWrite() {
        val index = SectionConnectivityIndex()
        val key = SectionPos.asLong(0, 0, 0)

        // Only set WEST -> EAST bit (dir 4 to dir 5)
        val westFace = Direction.WEST.ordinal
        val eastFace = Direction.EAST.ordinal
        val oneWayBit = 1L shl (westFace * 6 + eastFace)

        index.put(key, oneWayBit)
        val readBack = index.connectivity(key)

        val returnBit = 1L shl (eastFace * 6 + westFace)
        assertEquals(oneWayBit or returnBit, readBack, "Index must symmetrize one-way direction links")

        // Test all pairs (f, g)
        for (f in 0 until 6) {
            for (g in 0 until 6) {
                val pairBit = 1L shl (f * 6 + g)
                val pairKey = SectionPos.asLong(f, g, 0)
                index.put(pairKey, pairBit)
                val expected = pairBit or (1L shl (g * 6 + f))
                assertEquals(expected, index.connectivity(pairKey))
            }
        }
    }

    @Test
    fun noOpDetectionIgnoresIdenticalPutsAndAbsentFullRemovals() {
        val index = SectionConnectivityIndex()
        val d = domain(0, 0, radius = 2)
        index.focus(d)

        val initialVersion = index.relevantVersion
        val key = SectionPos.asLong(2, 0, 2) // Inside domain box

        // Absent key put FULL_FACE_CONNECTIVITY is a no-op
        index.put(key, FULL_FACE_CONNECTIVITY)
        assertEquals(initialVersion, index.relevantVersion, "Putting FULL on absent key should not touch version")

        // Absent key remove is a no-op
        index.remove(key)
        assertEquals(initialVersion, index.relevantVersion, "Removing absent key should not touch version")

        // First non-FULL put changes version
        index.put(key, 0L)
        val versionAfterPut = index.relevantVersion
        assertNotEquals(initialVersion, versionAfterPut)

        // Putting the exact same value again is a no-op
        index.put(key, 0L)
        assertEquals(versionAfterPut, index.relevantVersion, "Putting identical value should not advance version")

        // Removing the non-FULL key advances version
        index.remove(key)
        assertNotEquals(versionAfterPut, index.relevantVersion)
    }

    @Test
    fun focusBoxFilteringIgnoresChangesOutsideDomain() {
        val index = SectionConnectivityIndex()
        val d = domain(0, 0, radius = 2) // X: 0..4, Z: 0..4
        index.focus(d)

        val initialVersion = index.relevantVersion

        // Key outside domain (e.g. X=10, Z=10)
        val outsideKey = SectionPos.asLong(10, 0, 10)
        index.put(outsideKey, 0L)
        assertEquals(initialVersion, index.relevantVersion, "Changes outside focus box must not increment version")

        index.remove(outsideKey)
        assertEquals(initialVersion, index.relevantVersion, "Removals outside focus box must not increment version")

        // Key inside domain (e.g. X=2, Z=2)
        val insideKey = SectionPos.asLong(2, 0, 2)
        index.put(insideKey, 0L)
        assertNotEquals(initialVersion, index.relevantVersion, "Changes inside focus box must increment version")
    }

    @Test
    fun clearResetsIndexAndAdvancesVersion() {
        val index = SectionConnectivityIndex()
        val key = SectionPos.asLong(0, 0, 0)
        index.put(key, 0L)
        assertEquals(0L, index.connectivity(key))

        val vBefore = index.relevantVersion
        index.clear()

        assertEquals(vBefore + 1, index.relevantVersion)
        assertEquals(FULL_FACE_CONNECTIVITY, index.connectivity(key))
    }
}

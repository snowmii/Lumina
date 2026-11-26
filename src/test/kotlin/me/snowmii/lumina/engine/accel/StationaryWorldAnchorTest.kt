package me.snowmii.lumina.engine.accel

import net.minecraft.core.SectionPos.SECTION_SIZE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StationaryWorldAnchorTest {
    private val renderDistance = 32 * SECTION_SIZE

    @Test fun `ordinary section crossings preserve the exact published anchor`() {
        val anchor = StationaryWorldAnchor.at(1.5, 64.0, 3.0)
        for (x in -128..128) assertSame(anchor, anchor.select(x.toDouble(), 72.0, 15.0, renderDistance))
        assertEquals(1L, anchor.version)
    }

    @Test fun `threshold is strict on all three axes including fractional travel`() {
        val anchor = StationaryWorldAnchor.at(0.0, 0.0, 0.0)
        val distance = renderDistance.toDouble()
        assertSame(anchor, anchor.select(distance, -distance, distance, renderDistance))
        assertEquals(2L, anchor.select(distance + 0.001, 0.0, 0.0, renderDistance).version)
        assertEquals(2L, anchor.select(0.0, -distance - 0.001, 0.0, renderDistance).version)
        assertEquals(2L, anchor.select(0.0, 0.0, distance + 0.001, renderDistance).version)
        assertEquals(2L, anchor.select(distance, 0.0, 0.0, renderDistance / 2).version)
    }

    @Test fun `negative positions snap down to the section grid`() {
        val anchor = StationaryWorldAnchor.at(-0.01, -16.01, -32.0)
        assertEquals(-16L, anchor.blockX)
        assertEquals(-32L, anchor.blockY)
        assertEquals(-32L, anchor.blockZ)
    }

    @Test fun `uncommitted candidate does not change the live origin`() {
        val live = StationaryWorldAnchor.at(0.0, 64.0, 0.0)
        val candidate = live.select(8192.5, 64.0, 0.0, renderDistance)
        assertEquals(0L, live.blockX)
        assertEquals(1L, live.version)
        assertEquals(8192L, candidate.blockX)
        assertEquals(2L, candidate.version)
        assertSame(candidate, candidate.select(8208.0, 64.0, 0.0, renderDistance))
        assertEquals(3L, candidate.select(-8192.0, 64.0, 0.0, renderDistance).version)
    }

    @Test fun `large world coordinates retain submillimeter precision after reanchor`() {
        val anchor = StationaryWorldAnchor.at(29_999_999.875, -30_000_000.125, 29_999_983.75)
        val localX = (29_999_999.875 - anchor.blockX).toFloat()
        val localY = (-30_000_000.125 - anchor.blockY).toFloat()
        assertEquals(15.875f, localX)
        assertEquals(15.875f, localY)
        assertTrue(Math.ulp(renderDistance.toFloat()) < 0.001f)
    }

    @Test fun `invalid camera coordinates cannot poison the origin`() {
        assertFailsWith<IllegalArgumentException> { StationaryWorldAnchor.at(Double.NaN, 0.0, 0.0) }
        val anchor = StationaryWorldAnchor.at(0.0, 0.0, 0.0)
        assertFailsWith<IllegalArgumentException> { anchor.select(0.0, Double.POSITIVE_INFINITY, 0.0, renderDistance) }
    }
}

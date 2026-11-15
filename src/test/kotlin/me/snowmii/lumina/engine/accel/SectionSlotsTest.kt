package me.snowmii.lumina.engine.accel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SectionSlotsTest {
    @Test
    fun supportsTallWorldAtMaximumConfiguredRadius() {
        val slots = SectionSlots(64)
        slots.beginTransaction()
        repeat(65 * 65 * 24) { index ->
            assertEquals(index, slots.register(index.toLong(), index.toLong() + 1))
        }
        slots.commitTransaction()
        assertEquals(65 * 65 * 24, slots.activeCount)
        slots.beginTransaction()
        slots.unregister(10L)
        assertEquals(10, slots.register(-1L, 42L))
        slots.rollbackTransaction()
        assertEquals(10, slots.getSlot(10L))
    }

    @Test
    fun rollbackRestoresReusedSlotAndGrowth() {
        val slots = SectionSlots(1)
        slots.beginTransaction()
        assertEquals(0, slots.register(10L, 100L))
        slots.commitTransaction()

        slots.beginTransaction()
        slots.unregister(10L)
        assertEquals(0, slots.register(20L, 200L))
        assertEquals(1, slots.register(30L, 300L))
        slots.rollbackTransaction()

        assertEquals(1, slots.capacity)
        assertEquals(0, slots.getSlot(10L))
        assertEquals(100L, slots.getBlasAddress(0))
        assertEquals(-1, slots.getSlot(20L))
        assertEquals(-1, slots.getSlot(30L))
        assertTrue(slots.isAllocated(0))
        assertFalse(slots.isAllocated(1))
    }
}

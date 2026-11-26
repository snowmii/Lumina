package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.CompletionRing
import me.snowmii.lumina.vk.GpuCompletionToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AccelerationOwnershipTest {
    @Test
    fun completionRingDefersInsteadOfReusingBusySlots() {
        val ring = CompletionRing(3)
        val completed = GpuCompletionToken(1, 0)
        val first = assertNotNull(ring.acquire(completed))
        ring.markUsed(first, GpuCompletionToken(1, 3))
        val second = assertNotNull(ring.acquire(completed, first))
        ring.markUsed(second, GpuCompletionToken(1, 3))
        val third = assertNotNull(ring.acquire(completed, second))
        ring.markUsed(third, GpuCompletionToken(1, 3))

        assertNull(ring.acquire(completed, third))
        assertEquals(1, ring.deferrals)
    }
}

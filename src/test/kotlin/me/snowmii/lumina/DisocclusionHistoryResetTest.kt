package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DisocclusionHistoryResetTest {
    @Test
    fun explicitResetIsCoalescedAndConsumedOnce() {
        val renderer = LuminaRenderer()
        assertFalse(renderer.consumeHistoryReset())
        renderer.requestHistoryReset()
        renderer.requestHistoryReset()
        assertTrue(renderer.consumeHistoryReset())
        assertFalse(renderer.consumeHistoryReset())
        renderer.requestHistoryReset()
        assertTrue(renderer.consumeHistoryReset())
        assertFalse(renderer.consumeHistoryReset())
    }
}

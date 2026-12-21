package me.snowmii.lumina

import me.snowmii.lumina.session.LuminaSession
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DisocclusionHistoryResetTest {
    @Test
    fun explicitResetIsCoalescedAndConsumedOnce() {
        val session = LuminaSession()
        assertFalse(session.consumeHistoryReset())
        session.requestHistoryReset()
        session.requestHistoryReset()
        assertTrue(session.consumeHistoryReset())
        assertFalse(session.consumeHistoryReset())
        session.requestHistoryReset()
        assertTrue(session.consumeHistoryReset())
        assertFalse(session.consumeHistoryReset())
    }
}

package me.snowmii.lumina

import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DisocclusionHistoryResetTest {
    @Test
    fun routineSectionUpdatesPreserveAccumulation() {
        val renderer = LuminaRenderer()
        repeat(60) {
            renderer.markSectionUncompiled(SectionPos.asLong(0, 4, 0))
            renderer.markSectionUncompiled(SectionPos.asLong(10, 4, 10))
            assertFalse(renderer.consumeHistoryReset())
        }
    }

    @Test
    fun explicitResetIsCoalescedAndConsumedOnce() {
        val renderer = LuminaRenderer()
        renderer.requestHistoryReset()
        renderer.requestHistoryReset()
        renderer.markSectionUncompiled(SectionPos.asLong(0, 4, 0))
        assertTrue(renderer.consumeHistoryReset())
        assertFalse(renderer.consumeHistoryReset())
        renderer.requestHistoryReset()
        assertTrue(renderer.consumeHistoryReset())
        assertFalse(renderer.consumeHistoryReset())
    }
}

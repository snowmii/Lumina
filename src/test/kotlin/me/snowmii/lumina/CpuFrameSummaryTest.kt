package me.snowmii.lumina

import me.snowmii.vklib.api.ProfileLabel
import me.snowmii.vklib.api.ProfileSpan
import kotlin.test.Test
import kotlin.test.assertEquals

class CpuFrameSummaryTest {
    @Test
    fun averagesMissingScopesAsZeroAndUsesOneFrameForMaxBreakdown() {
        val fast = listOf(span(1, "frame", 10), span(1, "update", 4))
        val slow = listOf(span(2, "frame", 100), span(2, "accel", 80), span(2, "accel-wait", 60))

        val result = summarizeCpuFrames(listOf(fast, slow))

        assertEquals(CpuZoneSummary(55, 100), result["frame"])
        assertEquals(CpuZoneSummary(2, 0), result["update"])
        assertEquals(CpuZoneSummary(40, 80), result["accel"])
        assertEquals(CpuZoneSummary(30, 60), result["accel-wait"])
    }

    private fun span(frame: Long, label: String, duration: Long) = ProfileSpan(
        frame, frame, ProfileLabel(label.length, label), ProfileSpan.Domain.CPU, 1, 0, 0, duration,
    )
}

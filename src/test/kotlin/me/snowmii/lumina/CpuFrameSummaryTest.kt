package me.snowmii.lumina

import me.snowmii.vklib.api.ProfileLabel
import me.snowmii.vklib.api.ProfileSpan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CpuFrameSummaryTest {
    @Test
    fun averagesMissingScopesAsZeroAndUsesTruePeakForMax() {
        val fast = listOf(span(1, "frame", 10), span(1, "update", 4))
        val slow = listOf(span(2, "frame", 100), span(2, "accel", 80), span(2, "accel-select", 60))

        val result = summarizeCpuFrames(listOf(fast, slow))

        assertEquals(CpuZoneSummary(55, 100), result["frame"])
        assertEquals(CpuZoneSummary(2, 4), result["update"])
        assertEquals(CpuZoneSummary(40, 80), result["accel"])
        assertEquals(CpuZoneSummary(30, 60), result["accel-select"])
    }

    @Test
    fun nestedSectionsKeepParentTotalsForHierarchicalDisplay() {
        val frame = listOf(
            span(1, "frame", 100, id = 1),
            span(1, "lumina", 70, id = 2, parent = 1),
            span(1, "accel", 40, id = 3, parent = 2),
            span(1, "accel-select", 10, id = 4, parent = 3),
        )

        val result = summarizeCpuFrames(listOf(frame))

        assertEquals(CpuZoneSummary(100, 100), result["frame"])
        assertEquals(CpuZoneSummary(70, 70), result["lumina"])
        assertEquals(CpuZoneSummary(40, 40), result["accel"])
        assertEquals(CpuZoneSummary(10, 10), result["accel-select"])
    }

    @Test
    fun gpuSectionsKeepParentTotalsForHierarchicalDisplay() {
        val gpu = listOf(
            span(1, "g-maintain", 40, id = 1),
            span(1, "g-taker", 10, id = 2, parent = 1),
        )

        val result = summarizeGpuFrames(listOf(gpu))

        assertEquals(CpuZoneSummary(40, 40), result["g-maintain"])
        assertEquals(CpuZoneSummary(10, 10), result["g-taker"])
    }

    @Test
    fun layoutFormatsStructuredHierarchicalHud() {
        val lines = LuminaFrameProfiler.debugLines()

        assertTrue(lines.first().startsWith("[Frame]"))
        assertTrue(lines.any { "Lumina Cost" in it })
        assertTrue(lines.any { "Minecraft" in it })
        assertTrue(lines.any { "Lumina RT" in it })
        assertTrue(lines.any { "Total GI" in it })
        assertTrue(lines.any { "AS Build" in it })
        assertTrue(lines.all { it.length < 90 })
    }

    private fun span(
        frame: Long,
        label: String,
        duration: Long,
        id: Long = frame,
        parent: Long = 0,
    ) = ProfileSpan(
        id, frame, ProfileLabel(label.length, label), ProfileSpan.Domain.CPU, 1, parent, 0, duration,
    )
}

package me.snowmii.lumina.debug

import me.snowmii.lumina.vk.Profiler.ProfileLabel
import me.snowmii.lumina.vk.Profiler.ProfileSpan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CpuFrameSummaryTest {
    @Test
    fun hudMillisecondsPreservePrecisionAndRoundAcrossMillisecondBoundaries() {
        for ((nanos, expected) in listOf(0L to "0.000", 499L to "0.000", 500L to "0.001",
            1_499L to "0.001", 1_500L to "0.002", 999_499L to "0.999", 999_500L to "1.000",
            12_345_678L to "12.346", 1_000_000_000L to "1000.000")) {
            assertEquals(expected, profilerMilliseconds(nanos))
        }
    }

    @Test
    fun cachedValuesIncludeLateChildrenAndExpireWithTheirFrame() {
        val window = ProfileFrameWindow()
        window.add(span(20, "frame", 100), 0)
        window.add(span(3, "frame", 200), 1_000_000_000)
        window.add(span(20, "update", 4), 1_000_000_001)
        window.add(span(20, "update", 6), 1_000_000_002)
        assertEquals(10L, window.valuesByFrame().values.first().getLong("update"))
        assertEquals(20L, window.latestFrameId())
        window.trim(3_000_000_001)
        assertEquals(listOf(mapOf("frame" to 200L)), window.valuesByFrame().values.toList())
        assertEquals(3L, window.latestFrameId())
        window.clear()
        assertTrue(window.valuesByFrame().isEmpty())
        assertEquals(null, window.latestFrameId())
    }

    @Test
    fun expirationUsesArrivalOrderAndKeepsTheCutoffFrame() {
        val window = ProfileFrameWindow()
        window.add(span(20, "frame", 10), 0)
        window.add(span(3, "frame", 20), 1_000_000_000)
        window.add(span(21, "frame", 30), 2_000_000_000)
        window.trim(4_000_000_000)
        assertEquals(listOf(3L, 21L), window.valuesByFrame().keys.toList())
        window.trim(6_000_000_000)
        assertTrue(window.valuesByFrame().isEmpty())
    }

    @Test
    fun interleavedPollsMergeByFrameAndExpireTogether() {
        val window = ProfileFrameWindow()
        window.add(span(1, "frame", 108), 0)
        window.add(span(2, "frame", 200), 1_000_000_000)
        window.add(span(1, "update", 3), 1_000_000_001)
        window.add(span(1, "update", 105), 1_000_000_002)
        assertEquals(2, window.valuesByFrame().size)
        assertEquals(108L, window.valuesByFrame().getValue(1).getLong("update"))
        window.trim(3_000_000_001)
        assertEquals(listOf(mapOf("frame" to 200L)), window.valuesByFrame().values.toList())
    }

    @Test
    fun averagesMissingScopesAsZeroAndUsesTruePeakForMax() {
        val fast = listOf(span(1, "frame", 10), span(1, "update", 4))
        val slow = listOf(span(2, "frame", 100), span(2, "accel", 80), span(2, "accel-select", 60))

        val partial = listOf(span(3, "update", 1000))
        val summary = summarizeCpuWork(window(fast, slow, partial).valuesByFrame())
        val result = summary.zones

        assertEquals(CpuZoneSummary(55, 100), result["frame"])
        assertEquals(CpuZoneSummary(2, 4), result["update"])
        assertEquals(CpuZoneSummary(40, 80), result["accel"])
        assertEquals(CpuZoneSummary(30, 60), result["accel-select"])
        assertEquals(2L, summary.peak?.frameId)
    }

    @Test
    fun nestedSectionsKeepParentTotalsForHierarchicalDisplay() {
        val frame = listOf(
            span(1, "frame", 100, id = 1),
            span(1, "lumina", 70, id = 2, parent = 1),
            span(1, "accel", 40, id = 3, parent = 2),
            span(1, "accel-select", 10, id = 4, parent = 3),
        )

        val result = summarizeCpuWork(window(frame).valuesByFrame()).zones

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

        val (result, _) = summarizeGpuValues(window(gpu).valuesByFrame().values)

        assertEquals(CpuZoneSummary(40, 40), result["g-maintain"])
        assertEquals(CpuZoneSummary(10, 10), result["g-taker"])
    }

    @Test
    fun hudGpuSummaryUsesSeparateCountsForWholeFramesAndGiFrames() {
        val window = ProfileFrameWindow()
        window.add(span(1, "g-frame", 100), 0)
        window.add(span(1, "g-world", 30), 0)
        window.add(span(2, "g-frame", 190), 1)
        window.add(span(2, "g-gi", 150), 1)
        window.add(span(2, "g-gi-prep", 60), 1)
        window.add(span(3, "g-frame", 160), 2)
        window.add(span(3, "g-gi", 100), 2)

        val (whole, gi) = summarizeGpuValues(window.valuesByFrame().values)

        assertEquals(CpuZoneSummary(150, 190), whole["g-frame"])
        assertEquals(CpuZoneSummary(10, 30), whole["g-world"])
        assertEquals(CpuZoneSummary(20, 60), whole["g-gi-prep"])
        assertEquals(CpuZoneSummary(125, 150), gi["g-gi"])
        assertEquals(CpuZoneSummary(30, 60), gi["g-gi-prep"])
        assertEquals(null, gi["g-world"])
    }

    @Test
    fun endToEndFrameBreakdownIncludesAllDetailedPhases() {
        val frame1 = listOf(
            span(1, "frame", 16_000_000, id = 1),
            span(1, "swapchain-acquire", 500_000, id = 2, parent = 1),
            span(1, "update", 2_000_000, id = 3, parent = 1),
            span(1, "world", 9_000_000, id = 4, parent = 1),
            span(1, "world-chunks", 2_500_000, id = 5, parent = 4),
            span(1, "world-features", 1_500_000, id = 6, parent = 4),
            span(1, "world-graph", 4_000_000, id = 7, parent = 4),
            span(1, "accel", 3_000_000, id = 8, parent = 7),
            span(1, "accel-plan", 800_000, id = 9, parent = 8),
            span(1, "accel-commit", 700_000, id = 10, parent = 8),
            span(1, "gui", 1_000_000, id = 11, parent = 1),
            span(1, "tasks", 300_000, id = 12, parent = 1),
            span(1, "swapchain-blit", 400_000, id = 13, parent = 1),
            span(1, "submit", 800_000, id = 14, parent = 1),
            span(1, "present", 1_200_000, id = 15, parent = 1),
            span(1, "frame-limiter", 800_000, id = 16, parent = 1),
        )

        val result = summarizeCpuWork(window(frame1).valuesByFrame()).zones

        assertEquals(CpuZoneSummary(16_000_000, 16_000_000), result["frame"])
        assertEquals(CpuZoneSummary(500_000, 500_000), result["swapchain-acquire"])
        assertEquals(CpuZoneSummary(2_000_000, 2_000_000), result["update"])
        assertEquals(CpuZoneSummary(9_000_000, 9_000_000), result["world"])
        assertEquals(CpuZoneSummary(2_500_000, 2_500_000), result["world-chunks"])
        assertEquals(CpuZoneSummary(1_500_000, 1_500_000), result["world-features"])
        assertEquals(CpuZoneSummary(4_000_000, 4_000_000), result["world-graph"])
        assertEquals(CpuZoneSummary(3_000_000, 3_000_000), result["accel"])
        assertEquals(CpuZoneSummary(800_000, 800_000), result["accel-plan"])
        assertEquals(CpuZoneSummary(700_000, 700_000), result["accel-commit"])
        assertEquals(CpuZoneSummary(1_000_000, 1_000_000), result["gui"])
        assertEquals(CpuZoneSummary(300_000, 300_000), result["tasks"])
        assertEquals(CpuZoneSummary(400_000, 400_000), result["swapchain-blit"])
        assertEquals(CpuZoneSummary(800_000, 800_000), result["submit"])
        assertEquals(CpuZoneSummary(1_200_000, 1_200_000), result["present"])
        assertEquals(CpuZoneSummary(800_000, 800_000), result["frame-limiter"])
    }

    private fun window(vararg frames: List<ProfileSpan>) = ProfileFrameWindow().apply {
        for (frame in frames) for (span in frame) add(span, 0)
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

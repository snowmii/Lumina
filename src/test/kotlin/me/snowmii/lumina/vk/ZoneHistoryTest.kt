package me.snowmii.lumina.vk

import me.snowmii.lumina.vk.debug.FrameInstrumentation.FrameSample
import me.snowmii.lumina.vk.debug.Profiler.ProfileLabel
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan.Domain
import me.snowmii.lumina.vk.debug.ZoneHistory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ZoneHistoryTest {
    private fun span(id: Long, parent: Long, name: String, ms: Long, domain: Domain = Domain.CPU, frame: Long = 1) =
        ProfileSpan(id, frame, ProfileLabel(0, name), domain, 0L, parent, 0L, ms * 1_000_000)

    @Test
    fun `waiting is not counted as work and repeated zones add up per frame`() {
        val history = ZoneHistory()
        val cpu = listOf(
            span(4, 3, "submit-wait", 5), span(3, 1, "submit", 6), span(2, 1, "render", 3), span(1, 0, "frame", 10),
        )
        val gpu = listOf(
            span(10, 0, "frame", 4, Domain.GPU), span(11, 10, "blas", 1, Domain.GPU), span(12, 10, "blas", 2, Domain.GPU),
        )
        history.add(FrameSample(1, 10.0, 0.0, cpu + gpu), 0L)
        val report = checkNotNull(history.report)

        assertEquals(5.0, report.cpuWork.mean, 1e-9)
        assertEquals(1.0, report.cpuWork.children.single { it.label == "submit" }.mean, 1e-9)
        assertEquals(5.0, report.waits.mean, 1e-9)
        assertEquals(3.0, report.gpu.children.single().max, 1e-9)
        assertFalse(report.gpuBound)
    }
}

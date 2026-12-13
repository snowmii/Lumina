package me.snowmii.lumina.debug.overlay

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.debug.TimingNode
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.setting.ConfigPanel
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.VulkanContext
import java.util.*

internal object TimingPanel {
    private const val NANOS_PER_MILLI = 1_000_000.0
    private const val CPU_COLOR = 0xFF60CDFF.toInt()
    private const val SYNC_COLOR = 0xFF8A93A3.toInt()
    private const val GPU_COLOR = 0xFFFFB454.toInt()
    private const val DETAILS_COLOR = 0xFFB48EFF.toInt()
    private const val BOUND_COLOR = 0xFFFF6B6B.toInt()
    private const val DETAILS_ID = "details"

    val panel = OverlayPanel(
        id = "timing", title = "Timing", width = 250, defaultX = 226, defaultY = 6,
        enabled = { LuminaConfig.timingOverlay }, content = ::content,
    )

    private fun content(): OverlayContent? {
        val report = LuminaFrameProfiler.timingReport() ?: return null
        val frame = report.frameMeanNanos
        val bound = if (report.gpuBound) "GPU-bound" else "CPU-bound"
        val subtitles = buildList {
            add(OverlayText("Lumina RT: ${rayTracingStatus()}", ConfigPanel.TEXT_DIM))
            if (LuminaConfig.referenceMode) {
                add(
                    OverlayText(
                        "Reference ${HardwarePathTracer.referenceSamples()} / ${LuminaConfig.referenceSamples} spp",
                        ConfigPanel.TEXT_DIM,
                    ),
                )
            }
            add(
                OverlayText(
                    String.format(Locale.ROOT, "%.0f FPS  %s", report.fps, bound),
                    if (report.gpuBound) BOUND_COLOR else ConfigPanel.ACCENT,
                ),
            )
        }
        val frameNode = OverlayNode("frame", "Frame", ms(frame), ms(report.frameMaxNanos), share = 1.0, color = CPU_COLOR)
        return OverlayContent(
            subtitles = subtitles,
            columns = OverlayColumns("avg", "max"),
            bar = emptyList(),
            nodes = listOf(
                frameNode,
                map(report.cpu, frame, CPU_COLOR),
                map(report.sync, frame, SYNC_COLOR),
                map(report.gpu, frame, GPU_COLOR),
                map(report.details, frame, DETAILS_COLOR),
            ),
        )
    }

    private fun map(node: TimingNode, scale: Long, color: Int, depth: Int = 0): OverlayNode = OverlayNode(
        id = node.id,
        label = node.label,
        value = node.text ?: ms(node.meanNanos),
        secondary = if (node.text == null) node.maxNanos?.let(::ms).orEmpty() else "",
        share = if (node.text == null && scale > 0L) node.meanNanos.toDouble() / scale else 0.0,
        color = color,
        expandedByDefault = depth == 0 && node.id != DETAILS_ID,
        children = node.children.map { map(it, scale, color, depth + 1) },
    )

    private fun ms(nanos: Long) = String.format(Locale.ROOT, "%.2f", nanos / NANOS_PER_MILLI)

    private fun rayTracingStatus(): String = when {
        !LuminaConfig.enabled -> "disabled"
        VulkanContext.getCurrent() == null -> "waiting for Vulkan"
        TerrainAccel.failure != null -> "disabled (${TerrainAccel.failure})"
        Lumina.luminaRenderer.tracedLastFrame -> if (HardwarePathTracer.serActive) "HW (SER)" else "HW"
        else -> "unavailable"
    }
}

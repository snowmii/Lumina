package me.snowmii.lumina.debug

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.ui.LuminaUi
import me.snowmii.lumina.ui.OverlayMouseHandler
import me.snowmii.lumina.ui.roundedRect
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.debug.ZoneHistory
import me.snowmii.lumina.vk.memory.GpuMemoryLedger
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.minecraft.client.DeltaTracker
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.resources.Identifier
import java.util.*
import kotlin.math.abs
import kotlin.math.roundToInt

object DebugOverlays : HudElement, OverlayMouseHandler {
    private class Row(
        val text: String,
        val color: Int = LuminaUi.TEXT,
        val columns: List<String> = emptyList(),
        val depth: Int = 0,
        val foldKey: String? = null,
        val share: Double = 0.0,
        val barColor: Int = 0,
    )

    private class Panel(
        val enabled: () -> Boolean,
        var x: Int,
        var y: Int,
        val width: Int,
        val rows: () -> List<Row>,
    ) {
        private var shown = emptyList<Row>()
        private var rowHeight = 1
        private val height get() = PAD * 2 + shown.size * rowHeight

        fun contains(mx: Double, my: Double) = mx >= x && mx < x + width && my >= y && my < y + height

        fun foldKeyAt(my: Double): String? = shown.getOrNull(Math.floorDiv((my - y).toInt() - PAD, rowHeight))?.foldKey

        fun render(graphics: GuiGraphicsExtractor, font: Font, screenW: Int, screenH: Int) {
            shown = rows()
            rowHeight = font.lineHeight + ROW_GAP
            x = x.coerceIn(0, (screenW - width).coerceAtLeast(0))
            y = y.coerceIn(0, (screenH - height).coerceAtLeast(0))
            graphics.roundedRect(x, y, x + width, y + height, LuminaUi.PANEL)
            shown.forEachIndexed { i, row -> render(row, y + PAD + i * rowHeight, graphics, font) }
        }

        private fun render(row: Row, top: Int, graphics: GuiGraphicsExtractor, font: Font) {
            val left = x + PAD + row.depth * INDENT
            val right = x + width - PAD
            val bar = ((right - left) * row.share.coerceIn(0.0, 1.0)).roundToInt()
            if (bar > 0) graphics.fill(left, top, left + bar, top + rowHeight - 1, row.barColor and 0xFFFFFF or BAR_ALPHA)
            row.columns.asReversed().forEachIndexed { i, value ->
                graphics.text(font, value, right - i * COLUMN_WIDTH - font.width(value), top + 1, row.color, false)
            }
            val label = when (row.foldKey) {
                null -> row.text
                in folded -> "\u25B8 ${row.text}"
                else -> "\u25BE ${row.text}"
            }
            val room = right - left - row.columns.size * COLUMN_WIDTH
            graphics.text(font, font.plainSubstrByWidth(label, room), left + 1, top + 1, row.color, false)
        }
    }

    private val folded = HashSet<String>()
    private val seen = HashSet<String>()

    private val vramPanel = Panel({ LuminaConfig.vramOverlay }, 8, 8, 210, ::vramRows)
    private val timingPanel = Panel({ LuminaConfig.timingOverlay }, 226, 8, 250, ::timingRows)
    private val panels = listOf(vramPanel, timingPanel)

    private var dragged: Panel? = null
    private var grabX = 0.0
    private var grabY = 0.0
    private var pressX = 0.0
    private var pressY = 0.0
    private var moved = false
    private var cachedVram: List<Row> = emptyList()
    private var cachedVramAt = 0L

    fun install() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("lumina", "debug"), this)
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, deltaTracker: DeltaTracker) {
        val mc = Minecraft.getInstance()
        val font = mc.font
        val w = mc.window.guiScaledWidth
        val h = mc.window.guiScaledHeight
        for (panel in panels) if (panel.enabled()) panel.render(graphics, font, w, h)
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double): Boolean {
        val panel = panels.lastOrNull { it.enabled() && it.contains(mouseX, mouseY) } ?: return false
        dragged = panel
        grabX = mouseX - panel.x
        grabY = mouseY - panel.y
        pressX = mouseX
        pressY = mouseY
        moved = false
        return true
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double): Boolean {
        val panel = dragged ?: return false
        if (!moved && abs(mouseX - pressX) + abs(mouseY - pressY) < DRAG_SLOP) return true
        moved = true
        panel.x = (mouseX - grabX).roundToInt()
        panel.y = (mouseY - grabY).roundToInt()
        return true
    }

    override fun mouseReleased(): Boolean {
        val panel = dragged ?: return false
        if (!moved) panel.foldKeyAt(pressY)?.let { if (!folded.add(it)) folded.remove(it) }
        dragged = null; moved = false
        return true
    }

    private fun vramRows(): List<Row> {
        val now = System.nanoTime()
        if (now - cachedVramAt < VRAM_REFRESH_NANOS && cachedVram.isNotEmpty()) return cachedVram
        cachedVramAt = now
        val breakdown = VulkanContext.getCurrent()?.let { GpuMemoryLedger.breakdown(it.vkDevice) }
            ?: return listOf(Row("VRAM: unavailable", LuminaUi.TEXT_DIM))
        cachedVram = buildList {
            add(Row("VRAM", LuminaUi.ACCENT, listOf("${breakdown.usage shr 20} / ${breakdown.budget shr 20} MiB")))
            for (g in breakdown.groups) {
                add(Row(g.name, columns = listOf("${g.bytes shr 20} MiB")))
                for (p in g.parts) add(Row(p.name, LuminaUi.TEXT_DIM, listOf("${p.bytes shr 20} MiB"), depth = 1))
            }
        }
        return cachedVram
    }

    private fun timingRows(): List<Row> {
        val report = FrameInstrumentation.timingReport() ?: return listOf(Row("Timing: sampling...", LuminaUi.TEXT_DIM))
        return buildList {
            val fps = (1000.0 / report.interval.mean).roundToInt()
            val color = if (report.gpuBound) GPU_COLOR else LuminaUi.ACCENT
            add(Row("$fps FPS  ${if (report.gpuBound) "GPU" else "CPU"}-bound", color, listOf("avg", "max"), foldKey = "timing"))
            Capture.status?.let { add(Row(it, LuminaUi.ACCENT)) }
            if ("timing" in folded) return@buildList
            if (LuminaConfig.referenceMode) {
                add(Row("Reference", columns = listOf("${Lumina.session.referenceSamples()} / ${LuminaConfig.referenceSamples} spp")))
            }
            addZone(report.interval, report.interval.mean, LuminaUi.ACCENT)
            addZone(report.cpuWork, report.interval.mean, LuminaUi.ACCENT)
            addZone(report.waits, report.interval.mean, LuminaUi.TEXT_DIM)
            addZone(report.gpu, report.interval.mean, GPU_COLOR)
            add(Row("${report.allocMb.label} MB", LuminaUi.TEXT_DIM, listOf(format(report.allocMb.mean), format(report.allocMb.max))))
        }
    }

    private fun MutableList<Row>.addZone(
        zone: ZoneHistory.Stat, frameMs: Double, barColor: Int, depth: Int = 0, parentKey: String = "",
    ) {
        val key = "$parentKey/${zone.label}".takeIf { zone.children.isNotEmpty() }
        if (key != null && seen.add(key) && depth > 0) folded += key
        add(
            Row(
                zone.label, if (depth == 0) LuminaUi.TEXT else LuminaUi.TEXT_DIM, listOf(format(zone.mean), format(zone.max)),
                depth, key, zone.mean / frameMs, barColor,
            ),
        )
        if (key != null && key !in folded) zone.children.forEach { addZone(it, frameMs, barColor, depth + 1, key) }
    }

    private fun format(value: Double) = String.format(Locale.ROOT, "%.2f", value)

    private const val PAD = 6
    private const val ROW_GAP = 2
    private const val INDENT = 8
    private const val COLUMN_WIDTH = 38
    private const val BAR_ALPHA = 0x48000000
    private const val GPU_COLOR = 0xFFFFB454.toInt()
    private const val DRAG_SLOP = 3.0
    private const val VRAM_REFRESH_NANOS = 500_000_000L
}

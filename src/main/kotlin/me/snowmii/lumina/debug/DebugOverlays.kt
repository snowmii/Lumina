package me.snowmii.lumina.debug

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.ui.LuminaUi
import me.snowmii.lumina.ui.OverlayMouseHandler
import me.snowmii.lumina.ui.roundedRect
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.debug.FrameInstrumentation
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
    private class Panel(
        val enabled: () -> Boolean,
        var x: Int,
        var y: Int,
        val width: Int,
        val lines: () -> List<Pair<String, Int>>,
    ) {
        var lastHeight = 0

        fun contains(mx: Double, my: Double) = mx >= x && mx < x + width && my >= y && my < y + lastHeight

        fun render(graphics: GuiGraphicsExtractor, font: Font, screenW: Int, screenH: Int) {
            val rows = lines()
            val h = PAD * 2 + rows.size * (font.lineHeight + LINE_GAP) - LINE_GAP
            x = x.coerceIn(0, (screenW - width).coerceAtLeast(0))
            y = y.coerceIn(0, (screenH - h).coerceAtLeast(0))
            lastHeight = h
            graphics.roundedRect(x, y, x + width, y + h, LuminaUi.PANEL)
            var cy = y + PAD
            for ((text, color) in rows) {
                graphics.text(font, font.plainSubstrByWidth(text, width - PAD * 2), x + PAD, cy, color, false)
                cy += font.lineHeight + LINE_GAP
            }
        }
    }

    private val vramPanel = Panel({ LuminaConfig.vramOverlay }, 8, 8, 210, ::vramLines)
    private val timingPanel = Panel({ LuminaConfig.timingOverlay }, 8, 120, 240, ::timingLines)
    private val panels = listOf(vramPanel, timingPanel)

    private var dragged: Panel? = null
    private var grabX = 0.0
    private var grabY = 0.0
    private var pressX = 0.0
    private var pressY = 0.0
    private var moved = false
    private var cachedVram: List<Pair<String, Int>> = emptyList()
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

    override fun mouseReleased(): Boolean = (dragged != null).also { dragged = null; moved = false }

    private fun vramLines(): List<Pair<String, Int>> {
        val now = System.nanoTime()
        if (now - cachedVramAt < VRAM_REFRESH_NANOS && cachedVram.isNotEmpty()) return cachedVram
        cachedVramAt = now
        val context = VulkanContext.getCurrent() ?: return listOf("VRAM: unavailable" to LuminaUi.TEXT_DIM)
        val breakdown = GpuMemoryLedger.breakdown(context.vkDevice) ?: return listOf("VRAM: unavailable" to LuminaUi.TEXT_DIM)
        val lines = ArrayList<Pair<String, Int>>()
        lines += String.format(
            Locale.ROOT,
            "VRAM  %d / %d MiB",
            breakdown.usage shr 20,
            breakdown.budget shr 20,
        ) to LuminaUi.ACCENT
        for (g in breakdown.groups) {
            lines += String.format(Locale.ROOT, "%s: %d MiB", g.name, g.bytes shr 20) to LuminaUi.TEXT
            for (p in g.parts) lines += String.format(Locale.ROOT, "  %s: %d MiB", p.name, p.bytes shr 20) to LuminaUi.TEXT_DIM
        }
        cachedVram = lines
        return lines
    }

    private fun timingLines(): List<Pair<String, Int>> {
        val r = FrameInstrumentation.timingReport() ?: return listOf("Timing: sampling..." to LuminaUi.TEXT_DIM)
        val lines = ArrayList<Pair<String, Int>>()
        lines += String.format(Locale.ROOT, "Timing  %.1f fps  %.2f ms", 1000.0 / r.frameMs, r.frameMs) to LuminaUi.ACCENT
        Capture.status?.let { lines += it to LuminaUi.ACCENT }
        if (LuminaConfig.referenceMode) {
            lines += "Reference ${Lumina.session.referenceSamples()} / ${LuminaConfig.referenceSamples} spp" to LuminaUi.TEXT
        }
        lines += String.format(Locale.ROOT, "GPU %.2f ms  Lumina %.2f ms", r.gpuFrameMs, r.luminaGpuMs) to LuminaUi.TEXT
        lines += String.format(Locale.ROOT, "Alloc %.2f MB/f", r.allocMbPerFrame) to LuminaUi.TEXT_DIM
        for (z in r.zones) {
            val tag = if (z.isGpu) "G" else "C"
            lines += String.format(
                Locale.ROOT,
                "%s %-16s %5.2f ms",
                tag,
                z.label,
                z.ms,
            ) to (if (z.isGpu) LuminaUi.TEXT else LuminaUi.TEXT_DIM)
        }
        return lines
    }

    private const val PAD = 6
    private const val LINE_GAP = 2
    private const val DRAG_SLOP = 3.0
    private const val VRAM_REFRESH_NANOS = 500_000_000L
}

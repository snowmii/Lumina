package me.snowmii.lumina.debug.overlay

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.ui.LuminaUi
import me.snowmii.lumina.ui.OverlayMouseHandler
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.GpuMemoryLedger
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.minecraft.client.DeltaTracker
import net.minecraft.client.gui.GuiGraphicsExtractor
import kotlin.math.abs
import kotlin.math.roundToInt

object DebugOverlay : HudElement, OverlayMouseHandler {
    private const val DRAG_SLOP = 3.0

    private val panels = mutableListOf(VramPanel.panel, TimingPanel.panel)
    private var dragged: OverlayPanel? = null
    private var grabX = 0.0
    private var grabY = 0.0
    private var pressX = 0.0
    private var pressY = 0.0
    private var moved = false

    fun install() {
        HudElementRegistry.addLast(Lumina.id("debug"), this)
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, deltaTracker: DeltaTracker) {
        val font = Lumina.mc.font
        val window = Lumina.mc.window
        for (panel in panels) {
            if (panel.enabled()) panel.render(graphics, font, window.guiScaledWidth, window.guiScaledHeight)
        }
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double): Boolean {
        val panel = panels.lastOrNull { it.enabled() && it.contains(mouseX, mouseY) } ?: return false
        panels.remove(panel)
        panels.add(panel)
        if (panel.inHeader(mouseX, mouseY)) {
            dragged = panel
            grabX = mouseX - panel.x
            grabY = mouseY - panel.y
            pressX = mouseX
            pressY = mouseY
            moved = false
        } else {
            panel.toggleFoldAt(mouseY)
        }
        return true
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double): Boolean {
        val panel = dragged ?: return false
        if (abs(mouseX - pressX) + abs(mouseY - pressY) > DRAG_SLOP) moved = true
        if (moved) panel.moveTo((mouseX - grabX).roundToInt(), (mouseY - grabY).roundToInt())
        return true
    }

    override fun mouseReleased(): Boolean {
        val panel = dragged ?: return false
        dragged = null
        if (moved) OverlayLayout.save() else panel.toggleCollapsed()
        return true
    }
}

internal object VramPanel {
    private val groupColors = mapOf(
        "Lumina" to 0xFF60CDFF.toInt(),
        "MC textures" to 0xFFFFB454.toInt(),
        "MC other" to 0xFFB48EFF.toInt(),
        "Outside VMA" to 0xFFFF6B6B.toInt(),
        "VMA free" to 0xFF5C6370.toInt(),
    )
    private const val BYTES_PER_MIB = 1L shl 20
    private const val VMA_FREE = "VMA free"

    val panel = OverlayPanel(
        id = "vram", title = "VRAM", width = 210, defaultX = 6, defaultY = 6,
        enabled = { LuminaConfig.vramOverlay }, content = ::content,
    )

    private fun content(): OverlayContent? {
        val vram = VulkanContext.getCurrent()?.vkDevice?.let(GpuMemoryLedger::breakdown) ?: return null
        val budget = vram.budget.coerceAtLeast(1L).toDouble()
        return OverlayContent(
            subtitles = listOf(OverlayText("${mib(vram.usage)} / ${mib(vram.budget)} MiB", LuminaUi.ACCENT)),
            columns = null,
            bar = vram.groups.filter { it.name != VMA_FREE }
                .map { BarSegment(it.bytes / budget, groupColors.getValue(it.name)) },
            nodes = vram.groups.map { group ->
                OverlayNode(
                    id = group.name, label = group.name, value = "${mib(group.bytes)}",
                    color = groupColors.getValue(group.name), swatch = true, expandedByDefault = true,
                    children = group.parts.map { OverlayNode("${group.name}/${it.name}", it.name, "${mib(it.bytes)}") },
                )
            },
        )
    }

    private fun mib(bytes: Long) = bytes / BYTES_PER_MIB
}

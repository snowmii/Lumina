package me.snowmii.lumina.debug.overlay

import me.snowmii.lumina.Lumina
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.minecraft.client.DeltaTracker
import net.minecraft.client.gui.GuiGraphicsExtractor
import kotlin.math.abs
import kotlin.math.roundToInt

object DebugOverlay : HudElement {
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

    fun mouseClicked(mouseX: Double, mouseY: Double): Boolean {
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

    fun mouseDragged(mouseX: Double, mouseY: Double): Boolean {
        val panel = dragged ?: return false
        if (abs(mouseX - pressX) + abs(mouseY - pressY) > DRAG_SLOP) moved = true
        if (moved) panel.moveTo((mouseX - grabX).roundToInt(), (mouseY - grabY).roundToInt())
        return true
    }

    fun mouseReleased(): Boolean {
        val panel = dragged ?: return false
        dragged = null
        if (moved) OverlayLayout.save() else panel.toggleCollapsed()
        return true
    }
}

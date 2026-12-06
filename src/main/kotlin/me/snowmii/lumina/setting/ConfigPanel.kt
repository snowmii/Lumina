/** human blessed **/
package me.snowmii.lumina.setting

import com.mojang.blaze3d.platform.InputConstants
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.debug.overlay.DebugOverlay
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.frame.DLSSIntegration
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.network.chat.Component
import kotlin.math.roundToInt

class ConfigPanel : Screen(Component.translatable("options.lumina.title")) {
    private val allRows = LuminaConfig.rows() + if (Lumina.dlssLoaded) DLSSIntegration.panelRows() else emptyList()
    private val rows: List<PanelRow> get() = allRows.filter { it.visible() }
    private val closeHint = Component.translatable("options.lumina.panel.close", OPEN_KEY.translatedKeyMessage)
    private var scroll = 0
    private var dragging: PanelRow.Slider? = null

    private val right get() = width - MARGIN
    private val left get() = right - PANEL_WIDTH
    private val listTop get() = MARGIN + PAD * 2 + font.lineHeight
    private val listBottom get() = height - MARGIN - PAD
    private val trackLeft get() = left + PAD
    private val trackRight get() = right - PAD
    private val contentHeight get() = rows.sumOf(::heightOf)

    private val maxScroll: Int get() = maxOf(0, contentHeight - (listBottom - listTop))

    private fun heightOf(row: PanelRow) = when (row) {
        is PanelRow.Section -> SECTION_HEIGHT
        is PanelRow.Slider -> SLIDER_HEIGHT
        else -> ROW_HEIGHT
    }

    private fun rowAt(x: Double, y: Double): Pair<PanelRow, Int>? {
        if (x < left || x >= right || y < listTop || y >= listBottom) return null
        var top = listTop - scroll
        for (row in rows) {
            val bottom = top + heightOf(row)
            if (y >= top && y < bottom) return (row to top).takeIf { row !is PanelRow.Section }
            top = bottom
        }
        return null
    }

    override fun isPauseScreen() = false

    override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) = Unit

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        graphics.roundedRect(left, MARGIN, right, height - MARGIN, PANEL)
        graphics.text(font, title, left + PAD, MARGIN + PAD, TEXT, false)
        graphics.text(font, closeHint, right - PAD - font.width(closeHint), MARGIN + PAD, TEXT_DIM, false)

        scroll = scroll.coerceAtMost(maxScroll)
        val hovered = rowAt(mouseX.toDouble(), mouseY.toDouble())
        graphics.enableScissor(left, listTop, right, listBottom)
        var top = listTop - scroll
        for (row in rows) {
            if (top + heightOf(row) > listTop && top < listBottom) drawRow(graphics, row, top, row === hovered?.first)
            top += heightOf(row)
        }
        graphics.disableScissor()

        val hint = hovered?.first?.hint ?: return
        val lines = font.split(hint, PANEL_WIDTH - PAD * 2)
        val cardTop = hovered.second.coerceAtMost(height - MARGIN - lines.size * font.lineHeight - PAD * 2)
        val cardRight = left - MARGIN
        graphics.roundedRect(
            cardRight - PANEL_WIDTH,
            cardTop,
            cardRight,
            cardTop + lines.size * font.lineHeight + PAD * 2,
            PANEL,
        )
        lines.forEachIndexed { i, line ->
            graphics.text(font, line, cardRight - PANEL_WIDTH + PAD, cardTop + PAD + i * font.lineHeight, TEXT_DIM, false)
        }
    }

    private fun drawRow(graphics: GuiGraphicsExtractor, row: PanelRow, top: Int, hovered: Boolean) {
        if (hovered) graphics.roundedRect(left + PAD / 2, top, right - PAD / 2, top + heightOf(row), HOVER)
        val valueColor = if (hovered) TEXT else TEXT_DIM
        when (row) {
            is PanelRow.Section -> graphics.text(
                font,
                row.label,
                left + PAD,
                top + SECTION_HEIGHT - font.lineHeight - 1,
                ACCENT,
                false,
            )

            is PanelRow.Toggle -> {
                drawLabel(graphics, row, top, SWITCH_HEIGHT * 2)
                drawSwitch(graphics, row.get(), top + (ROW_HEIGHT - SWITCH_HEIGHT) / 2)
            }

            is PanelRow.Cycle -> drawValue(graphics, row, top, "‹ ${row.value()} ›", valueColor)
            is PanelRow.Slider -> {
                drawValue(graphics, row, top, row.value(), valueColor)
                drawTrack(graphics, row.position().coerceIn(0.0, 1.0), top + SLIDER_HEIGHT - PAD / 2 - TRACK_THICKNESS)
            }
        }
    }

    private fun textY(top: Int) = top + (ROW_HEIGHT - font.lineHeight) / 2 + 1

    private fun drawLabel(graphics: GuiGraphicsExtractor, row: PanelRow, top: Int, controlWidth: Int) {
        val label = font.plainSubstrByWidth(row.label.string, trackRight - trackLeft - controlWidth - PAD)
        graphics.text(font, label, trackLeft, textY(top), TEXT, false)
    }

    private fun drawValue(graphics: GuiGraphicsExtractor, row: PanelRow, top: Int, value: String, color: Int) {
        drawLabel(graphics, row, top, font.width(value))
        graphics.text(font, value, trackRight - font.width(value), textY(top), color, false)
    }

    private fun drawSwitch(graphics: GuiGraphicsExtractor, on: Boolean, top: Int) {
        val switchLeft = trackRight - SWITCH_HEIGHT * 2
        graphics.roundedRect(switchLeft, top, trackRight, top + SWITCH_HEIGHT, if (on) ACCENT else TRACK)
        val knobLeft = if (on) trackRight - SWITCH_HEIGHT + 2 else switchLeft + 2
        graphics.roundedRect(
            knobLeft,
            top + 2,
            knobLeft + SWITCH_HEIGHT - 4,
            top + SWITCH_HEIGHT - 2,
            if (on) KNOB_ON else TEXT_DIM,
        )
    }

    private fun drawTrack(graphics: GuiGraphicsExtractor, position: Double, y: Int) {
        val knobX = trackLeft + (position * (trackRight - trackLeft)).roundToInt()
        graphics.fill(trackLeft, y, trackRight, y + TRACK_THICKNESS, TRACK)
        graphics.fill(trackLeft, y, knobX, y + TRACK_THICKNESS, ACCENT)
        graphics.roundedRect(
            knobX - TRACK_THICKNESS,
            y - TRACK_THICKNESS,
            knobX + TRACK_THICKNESS,
            y + TRACK_THICKNESS * 2,
            TEXT,
        )
    }

    private fun slideTo(row: PanelRow.Slider, x: Double) =
        row.setPosition(((x - trackLeft) / (trackRight - trackLeft)).coerceIn(0.0, 1.0))

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && DebugOverlay.mouseClicked(event.x(), event.y())) return true
        val row = rowAt(event.x(), event.y())?.first ?: return super.mouseClicked(event, doubleClick)
        val direction = if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) -1 else 1
        when (row) {
            is PanelRow.Toggle -> row.set(!row.get())
            is PanelRow.Cycle -> row.step(direction)
            is PanelRow.Slider -> {
                dragging = row
                slideTo(row, event.x())
            }

            is PanelRow.Section -> Unit
        }
        return true
    }

    override fun mouseDragged(event: MouseButtonEvent, dragX: Double, dragY: Double): Boolean {
        if (DebugOverlay.mouseDragged(event.x(), event.y())) return true
        val row = dragging ?: return super.mouseDragged(event, dragX, dragY)
        slideTo(row, event.x())
        return true
    }

    override fun mouseReleased(event: MouseButtonEvent): Boolean {
        DebugOverlay.mouseReleased()
        dragging = null
        return super.mouseReleased(event)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        scroll = (scroll - (scrollY * ROW_HEIGHT).roundToInt()).coerceIn(0, maxScroll)
        return true
    }

    private val movementKeys =
        with(minecraft.options) { listOf(keyUp, keyDown, keyLeft, keyRight, keyJump, keyShift, keySprint) }

    private fun passMovement(event: KeyEvent, down: Boolean): Boolean {
        val matching = movementKeys.filter { it.matches(event) }
        matching.forEach { it.isDown = down }
        return matching.isNotEmpty()
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (OPEN_KEY.matches(event)) {
            onClose()
            return true
        }
        return passMovement(event, true) || super.keyPressed(event)
    }

    override fun keyReleased(event: KeyEvent): Boolean = passMovement(event, false) || super.keyReleased(event)

    override fun removed() {
        LuminaConfig.saveConfig()
        HardwarePathTracer.precompileForConfig()
        super.removed()
    }

    companion object {
        private const val PANEL_WIDTH = 190
        private const val MARGIN = 6
        private const val PAD = 8
        private const val ROW_HEIGHT = 16
        private const val SLIDER_HEIGHT = 22
        private const val SECTION_HEIGHT = 18
        private const val SWITCH_HEIGHT = 8
        private const val TRACK_THICKNESS = 2

        internal const val PANEL = 0xD8202024.toInt()
        private const val HOVER = 0x14FFFFFF
        internal const val TRACK = 0x40FFFFFF
        internal const val TEXT = 0xFFF2F2F2.toInt()
        internal const val TEXT_DIM = 0xFFA0A4AA.toInt()
        internal const val ACCENT = 0xFF60CDFF.toInt()
        private const val KNOB_ON = 0xFF101418.toInt()

        internal val KEY_CATEGORY = KeyMapping.Category.register(Lumina.id("main"))

        private val OPEN_KEY = KeyMapping(
            "key.lumina.panel", InputConstants.KEY_DELETE, KEY_CATEGORY,
        )

        fun install() {
            KeyMappingHelper.registerKeyMapping(OPEN_KEY)
            ClientTickEvents.END_CLIENT_TICK.register { minecraft ->
                while (OPEN_KEY.consumeClick()) {
                    if (minecraft.gui.screen() == null && minecraft.level != null) minecraft.gui.setScreen(ConfigPanel())
                }
            }
        }
    }
}

internal fun GuiGraphicsExtractor.roundedRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
    fill(x0 + 1, y0, x1 - 1, y1, color)
    fill(x0, y0 + 1, x0 + 1, y1 - 1, color)
    fill(x1 - 1, y0 + 1, x1, y1 - 1, color)
}

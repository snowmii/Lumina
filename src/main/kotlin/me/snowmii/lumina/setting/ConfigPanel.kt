package me.snowmii.lumina.setting

import com.mojang.blaze3d.platform.InputConstants
import me.snowmii.lumina.Lumina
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
    private val allRows = LuminaConfig.rows() + extraRowsProvider()
    private val rows: List<PanelRow> get() = allRows.filter { it.visible() }
    private val closeHint = Component.translatable("options.lumina.panel.close", OPEN_KEY.translatedKeyMessage)
    private val movementKeys =
        with(minecraft.options) { listOf(keyUp, keyDown, keyLeft, keyRight, keyJump, keyShift, keySprint) }
    private var scroll = 0
    private var dragging: PanelRow.Slider? = null

    private val right get() = width - MARGIN
    private val left get() = right - PANEL_WIDTH
    private val listTop get() = MARGIN + PAD * 2 + font.lineHeight
    private val listBottom get() = height - MARGIN - PAD
    private val trackLeft get() = left + PAD
    private val trackRight get() = right - PAD
    private val maxScroll get() = maxOf(0, rows.sumOf(::heightOf) - (listBottom - listTop))

    private fun heightOf(row: PanelRow) = when (row) {
        is PanelRow.Section -> SECTION_HEIGHT; is PanelRow.Slider -> SLIDER_HEIGHT; else -> ROW_HEIGHT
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
        graphics.roundedRect(left, MARGIN, right, height - MARGIN, LuminaUi.PANEL)
        graphics.text(font, title, left + PAD, MARGIN + PAD, LuminaUi.TEXT, false)
        graphics.text(font, closeHint, right - PAD - font.width(closeHint), MARGIN + PAD, LuminaUi.TEXT_DIM, false)
        scroll = scroll.coerceAtMost(maxScroll)
        val hovered = rowAt(mouseX.toDouble(), mouseY.toDouble())
        graphics.enableScissor(left, listTop, right, listBottom)
        var top = listTop - scroll
        for (row in rows) {
            if (top + heightOf(row) > listTop && top < listBottom) drawRow(
                graphics,
                row,
                top,
                row === hovered?.first,
            ); top += heightOf(row)
        }
        graphics.disableScissor()
        val lines = hovered?.first?.hint?.let { font.split(it, PANEL_WIDTH - PAD * 2) } ?: return
        val cardTop = hovered.second.coerceAtMost(height - MARGIN - lines.size * font.lineHeight - PAD * 2)
        val cardLeft = left - MARGIN - PANEL_WIDTH
        graphics.roundedRect(cardLeft, cardTop, left - MARGIN, cardTop + lines.size * font.lineHeight + PAD * 2, LuminaUi.PANEL)
        lines.forEachIndexed { i, line ->
            graphics.text(
                font,
                line,
                cardLeft + PAD,
                cardTop + PAD + i * font.lineHeight,
                LuminaUi.TEXT_DIM,
                false,
            )
        }
    }

    private fun drawRow(graphics: GuiGraphicsExtractor, row: PanelRow, top: Int, hovered: Boolean) {
        if (hovered) graphics.roundedRect(left + PAD / 2, top, right - PAD / 2, top + heightOf(row), LuminaUi.HOVER)
        val textY = top + (ROW_HEIGHT - font.lineHeight) / 2 + 1
        fun label(ctrlW: Int) = graphics.text(
            font,
            font.plainSubstrByWidth(row.label.string, trackRight - trackLeft - ctrlW - PAD),
            trackLeft,
            textY,
            LuminaUi.TEXT,
            false,
        )

        fun value(text: String) = font.width(text).let { w ->
            label(w); graphics.text(
            font,
            text,
            trackRight - w,
            textY,
            if (hovered) LuminaUi.TEXT else LuminaUi.TEXT_DIM,
            false,
        )
        }
        when (row) {
            is PanelRow.Section -> graphics.text(
                font,
                row.label,
                left + PAD,
                top + SECTION_HEIGHT - font.lineHeight - 1,
                LuminaUi.ACCENT,
                false,
            )

            is PanelRow.Toggle -> {
                val on = row.get()
                val swL = trackRight - SWITCH_HEIGHT * 2
                val swT = top + (ROW_HEIGHT - SWITCH_HEIGHT) / 2
                label(SWITCH_HEIGHT * 2)
                graphics.roundedRect(swL, swT, trackRight, swT + SWITCH_HEIGHT, if (on) LuminaUi.ACCENT else LuminaUi.TRACK)
                val knobL = if (on) trackRight - SWITCH_HEIGHT + 2 else swL + 2
                graphics.roundedRect(
                    knobL,
                    swT + 2,
                    knobL + SWITCH_HEIGHT - 4,
                    swT + SWITCH_HEIGHT - 2,
                    if (on) LuminaUi.KNOB_ON else LuminaUi.TEXT_DIM,
                )
            }

            is PanelRow.Cycle -> value("‹ ${row.value()} ›")
            is PanelRow.Slider -> {
                value(row.value())
                val y = top + SLIDER_HEIGHT - PAD / 2 - TRACK_THICKNESS
                val knobX = trackLeft + (row.position().coerceIn(0.0, 1.0) * (trackRight - trackLeft)).roundToInt()
                graphics.fill(trackLeft, y, trackRight, y + TRACK_THICKNESS, LuminaUi.TRACK)
                graphics.fill(trackLeft, y, knobX, y + TRACK_THICKNESS, LuminaUi.ACCENT)
                graphics.roundedRect(
                    knobX - TRACK_THICKNESS,
                    y - TRACK_THICKNESS,
                    knobX + TRACK_THICKNESS,
                    y + TRACK_THICKNESS * 2,
                    LuminaUi.TEXT,
                )
            }
        }
    }

    private fun slideTo(row: PanelRow.Slider, x: Double) =
        row.setPosition(((x - trackLeft) / (trackRight - trackLeft)).coerceIn(0.0, 1.0))

    private fun passMovement(event: KeyEvent, down: Boolean) =
        movementKeys.filter { it.matches(event) }.onEach { it.isDown = down }.isNotEmpty()

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && overlayMouseHandler?.mouseClicked(
                event.x(),
                event.y(),
            ) == true
        ) return true
        val row = rowAt(event.x(), event.y())?.first ?: return super.mouseClicked(event, doubleClick)
        when (row) {
            is PanelRow.Toggle -> row.set(!row.get())
            is PanelRow.Cycle -> row.step(if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) -1 else 1)
            is PanelRow.Slider -> {
                dragging = row; slideTo(row, event.x())
            }

            is PanelRow.Section -> Unit
        }
        return true
    }

    override fun mouseDragged(event: MouseButtonEvent, dragX: Double, dragY: Double) =
        overlayMouseHandler?.mouseDragged(event.x(), event.y()) == true || dragging?.let {
            slideTo(
                it,
                event.x(),
            ); true
        } ?: super.mouseDragged(event, dragX, dragY)

    override fun mouseReleased(event: MouseButtonEvent) =
        run { overlayMouseHandler?.mouseReleased(); dragging = null; super.mouseReleased(event) }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double) =
        run { scroll = (scroll - (scrollY * ROW_HEIGHT).roundToInt()).coerceIn(0, maxScroll); true }

    override fun keyPressed(event: KeyEvent) = if (OPEN_KEY.matches(event)) {
        onClose(); true
    } else passMovement(event, true) || super.keyPressed(event)

    override fun keyReleased(event: KeyEvent) = passMovement(event, false) || super.keyReleased(event)
    override fun removed() {
        LuminaConfig.saveConfig(); onClosedCallback(); super.removed()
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
        private var extraRowsProvider: () -> List<PanelRow> = { emptyList() }
        private var onClosedCallback: () -> Unit = {}
        private var overlayMouseHandler: OverlayMouseHandler? = null
        private val OPEN_KEY = KeyMapping("key.lumina.panel", InputConstants.KEY_DELETE, LuminaUi.KEY_CATEGORY)

        fun install(
            extraRows: () -> List<PanelRow> = { emptyList() },
            onClosed: () -> Unit = {},
            overlayMouse: OverlayMouseHandler? = null,
        ) {
            extraRowsProvider = extraRows; onClosedCallback = onClosed; overlayMouseHandler = overlayMouse
            KeyMappingHelper.registerKeyMapping(OPEN_KEY)
            ClientTickEvents.END_CLIENT_TICK.register { mc ->
                while (OPEN_KEY.consumeClick()) if (mc.gui.screen() == null && mc.level != null) {
                    LuminaConfig.loadConfig()
                    mc.gui.setScreen(ConfigPanel())
                }
            }
        }
    }
}

object LuminaUi {
    const val PANEL = 0xD8202024.toInt()
    const val HOVER = 0x14FFFFFF
    const val TRACK = 0x40FFFFFF
    const val TEXT = 0xFFF2F2F2.toInt()
    const val TEXT_DIM = 0xFFA0A4AA.toInt()
    const val ACCENT = 0xFF60CDFF.toInt()
    const val KNOB_ON = 0xFF101418.toInt()

    val KEY_CATEGORY: KeyMapping.Category by lazy {
        KeyMapping.Category.register(Lumina.id("main"))
    }
}

interface OverlayMouseHandler {
    fun mouseClicked(mouseX: Double, mouseY: Double): Boolean
    fun mouseDragged(mouseX: Double, mouseY: Double): Boolean
    fun mouseReleased(): Boolean
}

fun GuiGraphicsExtractor.roundedRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
    fill(x0 + 1, y0, x1 - 1, y1, color)
    fill(x0, y0 + 1, x0 + 1, y1 - 1, color)
    fill(x1 - 1, y0 + 1, x1, y1 - 1, color)
}

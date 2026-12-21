package me.snowmii.lumina.ui

import net.minecraft.client.KeyMapping
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.resources.Identifier

object LuminaUi {
    const val PANEL = 0xD8202024.toInt()
    const val HOVER = 0x14FFFFFF
    const val TRACK = 0x40FFFFFF
    const val TEXT = 0xFFF2F2F2.toInt()
    const val TEXT_DIM = 0xFFA0A4AA.toInt()
    const val ACCENT = 0xFF60CDFF.toInt()
    const val KNOB_ON = 0xFF101418.toInt()

    val KEY_CATEGORY: KeyMapping.Category by lazy {
        KeyMapping.Category.register(Identifier.fromNamespaceAndPath("lumina", "main"))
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

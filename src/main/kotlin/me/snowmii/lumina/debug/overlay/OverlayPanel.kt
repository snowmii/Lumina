package me.snowmii.lumina.debug.overlay

import me.snowmii.lumina.setting.ConfigPanel
import me.snowmii.lumina.setting.roundedRect
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import kotlin.math.roundToInt

internal class OverlayPanel(
    val id: String,
    private val title: String,
    private val width: Int,
    private val defaultX: Int,
    private val defaultY: Int,
    val enabled: () -> Boolean,
    private val content: () -> OverlayContent?,
) {
    private class FoldTarget(val top: Int, val bottom: Int, val key: String, val expandedByDefault: Boolean)

    private val state get() = OverlayLayout.panel(id, defaultX, defaultY)
    private var foldTargets = emptyList<FoldTarget>()
    private var headerHeight = 0
    private var height = 0

    val x get() = state.x
    val y get() = state.y

    fun moveTo(newX: Int, newY: Int) {
        state.x = newX
        state.y = newY
    }

    fun contains(mouseX: Double, mouseY: Double) =
        mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + height

    fun inHeader(mouseX: Double, mouseY: Double) = contains(mouseX, mouseY) && mouseY < y + headerHeight

    fun toggleCollapsed() = OverlayLayout.toggleCollapsed(state)

    fun toggleFoldAt(mouseY: Double): Boolean {
        val target = foldTargets.firstOrNull { mouseY >= it.top && mouseY < it.bottom } ?: return false
        OverlayLayout.toggleFold(target.key, target.expandedByDefault)
        return true
    }

    fun render(graphics: GuiGraphicsExtractor, font: Font, screenWidth: Int, screenHeight: Int) {
        val body = if (state.collapsed) null else content()
        val rows = body?.let { flatten(it.nodes) }.orEmpty()
        val rowHeight = font.lineHeight + ROW_GAP
        headerHeight = font.lineHeight + PAD
        height = headerHeight + if (body == null) 0 else
            PAD / 2 + body.subtitles.size * rowHeight + (if (body.bar.isEmpty()) 0 else BAR_HEIGHT + PAD / 2) +
                (if (body.columns == null) 0 else rowHeight) + rows.size * rowHeight + PAD / 2

        state.x = state.x.coerceIn(0, maxOf(0, screenWidth - width))
        state.y = state.y.coerceIn(0, maxOf(0, screenHeight - height))
        val left = x
        val top = y
        val right = left + width

        graphics.roundedRect(left, top, right, top + height, ConfigPanel.PANEL)
        graphics.fill(left + 1, top, right - 1, top + headerHeight, HEADER)
        chevron(graphics, left + PAD, top + (headerHeight - CHEVRON) / 2, !state.collapsed, ConfigPanel.TEXT_DIM)
        graphics.text(font, title, left + PAD + CHEVRON + CHEVRON_GAP, top + PAD / 2 + 1, ConfigPanel.TEXT, false)
        foldTargets = emptyList()
        if (body == null) return

        var cursor = top + headerHeight + PAD / 2
        val inner = right - PAD
        body.subtitles.forEach {
            graphics.text(font, it.text, left + PAD, cursor, it.color, false)
            cursor += rowHeight
        }
        if (body.bar.isNotEmpty()) {
            drawBar(graphics, body.bar, left + PAD, inner, cursor)
            cursor += BAR_HEIGHT + PAD / 2
        }
        val columnWidth = if (body.columns == null) 0 else font.width(COLUMN_SAMPLE) + COLUMN_GAP
        val valueRight = inner - columnWidth
        body.columns?.let {
            graphics.text(font, it.value, valueRight - font.width(it.value), cursor, ConfigPanel.TEXT_DIM, false)
            graphics.text(font, it.secondary, inner - font.width(it.secondary), cursor, ConfigPanel.TEXT_DIM, false)
            cursor += rowHeight
        }
        val targets = ArrayList<FoldTarget>()
        for ((node, depth) in rows) {
            drawRow(graphics, font, node, depth, left + PAD, inner, valueRight, cursor, rowHeight)
            if (node.children.isNotEmpty()) {
                targets += FoldTarget(cursor, cursor + rowHeight, foldKey(node), node.expandedByDefault)
            }
            cursor += rowHeight
        }
        foldTargets = targets
    }

    private fun drawRow(
        graphics: GuiGraphicsExtractor, font: Font, node: OverlayNode, depth: Int,
        left: Int, right: Int, valueRight: Int, top: Int, rowHeight: Int,
    ) {
        if (node.share > 0.0) {
            val barWidth = ((right - left) * node.share.coerceAtMost(1.0)).roundToInt()
            graphics.fill(left, top, left + barWidth, top + rowHeight - ROW_GAP, node.color and COLOR_MASK or SHARE_ALPHA)
        }
        val color = if (depth == 0) ConfigPanel.TEXT else ConfigPanel.TEXT_DIM
        val indent = left + depth * INDENT
        if (node.children.isNotEmpty()) {
            chevron(graphics, indent, top + (rowHeight - CHEVRON) / 2, isExpanded(node), ConfigPanel.TEXT_DIM)
        }
        var labelLeft = indent + CHEVRON + CHEVRON_GAP
        if (node.swatch) {
            graphics.fill(labelLeft, top + 1, labelLeft + SWATCH, top + 1 + SWATCH, node.color)
            labelLeft += SWATCH + CHEVRON_GAP
        }
        val valueLeft = valueRight - font.width(node.value)
        val label = font.plainSubstrByWidth(node.label, valueLeft - labelLeft - COLUMN_GAP)
        graphics.text(font, label, labelLeft, top, color, false)
        graphics.text(font, node.value, valueLeft, top, color, false)
        if (node.secondary.isNotEmpty()) {
            graphics.text(font, node.secondary, right - font.width(node.secondary), top, ConfigPanel.TEXT_DIM, false)
        }
    }

    private fun drawBar(graphics: GuiGraphicsExtractor, segments: List<BarSegment>, left: Int, right: Int, top: Int) {
        graphics.fill(left, top, right, top + BAR_HEIGHT, ConfigPanel.TRACK)
        val span = right - left
        var consumed = 0.0
        for (segment in segments) {
            val from = left + (span * consumed).roundToInt()
            consumed = (consumed + segment.fraction.coerceAtLeast(0.0)).coerceAtMost(1.0)
            graphics.fill(from, top, left + (span * consumed).roundToInt(), top + BAR_HEIGHT, segment.color)
        }
    }

    private fun chevron(graphics: GuiGraphicsExtractor, left: Int, top: Int, expanded: Boolean, color: Int) {
        for (step in 0 until CHEVRON / 2 + 1) {
            if (expanded) {
                graphics.fill(left + step, top + step, left + CHEVRON - step, top + step + 1, color)
            } else {
                graphics.fill(left + step, top + step, left + step + 1, top + CHEVRON - step, color)
            }
        }
    }

    private fun foldKey(node: OverlayNode) = "$id/${node.id}"

    private fun isExpanded(node: OverlayNode) = OverlayLayout.isExpanded(foldKey(node), node.expandedByDefault)

    private fun flatten(nodes: List<OverlayNode>, depth: Int = 0): List<Pair<OverlayNode, Int>> =
        nodes.flatMap { node ->
            listOf(node to depth) + if (isExpanded(node)) flatten(node.children, depth + 1) else emptyList()
        }

    private companion object {
        const val PAD = 8
        const val ROW_GAP = 1
        const val INDENT = 8
        const val CHEVRON = 5
        const val CHEVRON_GAP = 4
        const val SWATCH = 6
        const val BAR_HEIGHT = 6
        const val COLUMN_GAP = 6
        const val COLUMN_SAMPLE = "000.00"
        const val HEADER = 0x14FFFFFF
        const val COLOR_MASK = 0x00FFFFFF
        const val SHARE_ALPHA = 0x48000000
    }
}

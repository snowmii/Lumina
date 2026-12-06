package me.snowmii.lumina.debug.overlay

internal class OverlayNode(
    val id: String,
    val label: String,
    val value: String = "",
    val secondary: String = "",
    val share: Double = 0.0,
    val color: Int = 0,
    val swatch: Boolean = false,
    val expandedByDefault: Boolean = false,
    val children: List<OverlayNode> = emptyList(),
)

internal class OverlayText(val text: String, val color: Int)

internal class BarSegment(val fraction: Double, val color: Int)

internal class OverlayColumns(val value: String, val secondary: String)

internal class OverlayContent(
    val subtitles: List<OverlayText>,
    val columns: OverlayColumns?,
    val bar: List<BarSegment>,
    val nodes: List<OverlayNode>,
)

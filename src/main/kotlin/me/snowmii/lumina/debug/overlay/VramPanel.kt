package me.snowmii.lumina.debug.overlay

import me.snowmii.lumina.setting.ConfigPanel
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.GpuMemoryLedger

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
        val vram = VulkanContext.getCurrent()?.requireVkDevice()?.let(GpuMemoryLedger::breakdown) ?: return null
        val budget = vram.budget.coerceAtLeast(1L).toDouble()
        return OverlayContent(
            subtitles = listOf(OverlayText("${mib(vram.usage)} / ${mib(vram.budget)} MiB", ConfigPanel.ACCENT)),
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

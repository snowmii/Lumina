package me.snowmii.lumina

import com.mojang.blaze3d.platform.InputConstants
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.TonemapOperator
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.locale.Language
import net.minecraft.network.chat.Component
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

sealed class PanelRow(val label: Component, val hint: Component?) {
    class Section(label: Component) : PanelRow(label, null)
    class Toggle(label: Component, hint: Component?, val get: () -> Boolean, val set: (Boolean) -> Unit) : PanelRow(label, hint)
    class Cycle(label: Component, hint: Component?, val value: () -> String, val step: (Int) -> Unit) : PanelRow(label, hint)
    class Slider(
        label: Component, hint: Component?,
        val position: () -> Double, val setPosition: (Double) -> Unit, val value: () -> String,
    ) : PanelRow(label, hint)
}

internal fun sectionRow(key: String) = PanelRow.Section(Component.translatable(key))

internal fun toggleRow(key: String, get: () -> Boolean, set: (Boolean) -> Unit) =
    PanelRow.Toggle(Component.translatable(key), hintOf(key), get, set)

internal fun cycleRow(key: String, value: () -> String, step: (Int) -> Unit) =
    PanelRow.Cycle(Component.translatable(key), hintOf(key), value, step)

private fun hintOf(key: String): Component? =
    "$key.tooltip".takeIf(Language.getInstance()::has)?.let(Component::translatable)

private fun <E> choiceRow(key: String, values: List<E>, get: () -> E, name: (E) -> String, set: (E) -> Unit) =
    cycleRow(key, { Component.translatable(name(get())).string }) { direction ->
        set(values[Math.floorMod(values.indexOf(get()) + direction, values.size)])
    }

private fun sliderRow(key: String, position: () -> Double, setPosition: (Double) -> Unit, value: () -> String) =
    PanelRow.Slider(Component.translatable(key), hintOf(key), { position().coerceIn(0.0, 1.0) }, setPosition, value)

private fun intRow(key: String, range: IntRange, get: () -> Int, format: (Int) -> String = Int::toString, set: (Int) -> Unit) =
    sliderRow(
        key,
        { (get() - range.first).toDouble() / (range.last - range.first) },
        { set(range.first + (it * (range.last - range.first)).roundToInt()) },
        { format(get()) },
    )

private fun decimalRow(key: String, range: ClosedFloatingPointRange<Double>, get: () -> Double, format: (Double) -> String, set: (Double) -> Unit) =
    sliderRow(
        key,
        { (get() - range.start) / (range.endInclusive - range.start) },
        { set(range.start + it * (range.endInclusive - range.start)) },
        { format(get()) },
    )

private fun logRow(key: String, range: ClosedFloatingPointRange<Double>, get: () -> Double, format: (Double) -> String, set: (Double) -> Unit): PanelRow {
    val ratio = range.endInclusive / range.start
    return sliderRow(key, { ln(get() / range.start) / ln(ratio) }, { set(range.start * ratio.pow(it)) }, { format(get()) })
}

private fun fixed(digits: Int, suffix: String = ""): (Double) -> String =
    { String.format(Locale.ROOT, "%.${digits}f", it) + suffix }

private fun resetHistory() = Lumina.luminaRenderer.requestHistoryReset()

private fun luminaRows(): List<PanelRow> = listOf(
    sectionRow("options.lumina.section.general"),
    toggleRow("options.lumina.enabled", { LuminaConfig.enabled }) {
        LuminaConfig.enabled = it
        if (Lumina.mcDlssLoaded) DLSSIntegration.updateReferenceMode()
        HardwareRaySupport.refreshEnabled()
    },
    choiceRow("options.lumina.floating_text", FloatingTextMode.entries, { LuminaConfig.floatingTextMode }, FloatingTextMode::translationKey) {
        LuminaConfig.floatingTextMode = it
        resetHistory()
    },
    choiceRow("options.lumina.self", SelfMode.entries, { LuminaConfig.selfMode }, SelfMode::translationKey) {
        LuminaConfig.selfMode = it
        resetHistory()
    },
    toggleRow("options.lumina.reference_mode", { LuminaConfig.referenceMode }) {
        LuminaConfig.referenceMode = it
        HardwarePathTracer.resetReference()
    },
    logRow("options.lumina.reference_samples", 1.0..REFERENCE_SAMPLES_SLIDER_MAX, { LuminaConfig.referenceSamples.toDouble() }, { "${it.roundToInt()} spp" }) {
        LuminaConfig.referenceSamples = it.roundToInt()
        HardwarePathTracer.resetReference()
    },

    sectionRow("options.lumina.section.image"),
    toggleRow("options.lumina.auto_exposure", { LuminaConfig.autoExposure }) { LuminaConfig.autoExposure = it },
    decimalRow(
        "options.lumina.exposure_compensation",
        LuminaConfig.MIN_EXPOSURE_COMPENSATION..LuminaConfig.MAX_EXPOSURE_COMPENSATION,
        { LuminaConfig.exposureCompensation },
        { (if (it > 0.0) "+" else "") + fixed(1, " EV")(it) },
    ) { LuminaConfig.exposureCompensation = it },
    choiceRow("options.lumina.tonemap_operator", TonemapOperator.entries, { LuminaConfig.tonemapOperator }, TonemapOperator::translationKey) {
        LuminaConfig.tonemapOperator = it
        if (Lumina.mcDlssLoaded) DLSSIntegration.updateTonemapOperator(it.ordinal)
        resetHistory()
    },

    sectionRow("options.lumina.section.light"),
    decimalRow(
        "options.lumina.sun_azimuth",
        LuminaConfig.MIN_SUN_AZIMUTH_DEGREES..LuminaConfig.MAX_SUN_AZIMUTH_DEGREES,
        { LuminaConfig.sunAzimuthOffsetDegrees }, fixed(0, "°"),
    ) { LuminaConfig.sunAzimuthOffsetDegrees = it },
    decimalRow(
        "options.lumina.sun_intensity", LuminaConfig.MIN_SUN_INTENSITY..LuminaConfig.MAX_SUN_INTENSITY,
        { LuminaConfig.sunIntensityMultiplier }, fixed(1, "×"),
    ) { LuminaConfig.sunIntensityMultiplier = it },
    decimalRow(
        "options.lumina.sun_disk_size", LuminaConfig.MIN_SUN_DISK_SIZE_DEGREES..LuminaConfig.MAX_SUN_DISK_SIZE_DEGREES,
        { LuminaConfig.sunDiskSizeDegrees }, fixed(1, "°"),
    ) { LuminaConfig.sunDiskSizeDegrees = it },
    decimalRow(
        "options.lumina.block_light_intensity", LuminaConfig.MIN_BLOCK_LIGHT_INTENSITY..LuminaConfig.MAX_BLOCK_LIGHT_INTENSITY,
        { LuminaConfig.blockLightIntensityMultiplier }, fixed(1, "×"),
    ) { LuminaConfig.blockLightIntensityMultiplier = it },

    sectionRow("options.lumina.section.path"),
    intRow("options.lumina.taker_max_bounces", LuminaConfig.MIN_TAKER_MAX_BOUNCES..LuminaConfig.MAX_TAKER_MAX_BOUNCES, { LuminaConfig.takerMaxBounces }) {
        LuminaConfig.takerMaxBounces = it
    },
    intRow("options.lumina.diffuse_max_bounces", 0..LuminaConfig.MAX_TAKER_MAX_BOUNCES, { LuminaConfig.diffuseMaxBounces }) {
        LuminaConfig.diffuseMaxBounces = it
    },
    intRow("options.lumina.taker_samples_per_pixel", LuminaConfig.MIN_TAKER_SAMPLES..LuminaConfig.MAX_TAKER_SAMPLES, { LuminaConfig.takerSamplesPerPixel }) {
        LuminaConfig.takerSamplesPerPixel = it
        resetHistory()
    },
    toggleRow("options.lumina.russian_roulette", { LuminaConfig.russianRoulette }) {
        LuminaConfig.russianRoulette = it
        resetHistory()
    },
    toggleRow("options.lumina.sharc", { LuminaConfig.sharc }) {
        LuminaConfig.sharc = it
        resetHistory()
    },
    choiceRow("options.lumina.reflection_guides", ReflectionGuideMode.entries, { LuminaConfig.reflectionGuides }, ReflectionGuideMode::translationKey) {
        LuminaConfig.reflectionGuides = it
        resetHistory()
    },
    toggleRow("options.lumina.mip_bias", { LuminaConfig.mipBias }) {
        LuminaConfig.mipBias = it
        resetHistory()
    },

    sectionRow("options.lumina.section.lights"),
    toggleRow("options.lumina.nee_at", { LuminaConfig.neeAt }) {
        LuminaConfig.neeAt = it
        resetHistory()
    },
    intRow("options.lumina.nee_at_candidates", 1..LuminaConfig.MAX_NEE_AT_CANDIDATES, { LuminaConfig.neeAtCandidates }) { LuminaConfig.neeAtCandidates = it },
    intRow("options.lumina.nee_at_local_share", 0..100, { LuminaConfig.neeAtLocalShare }, { "$it%" }) { LuminaConfig.neeAtLocalShare = it },
    intRow("options.lumina.nee_at_global_feedback", 0..LuminaConfig.MAX_NEE_AT_GLOBAL_FEEDBACK, { LuminaConfig.neeAtGlobalFeedback }, { "$it%" }) {
        LuminaConfig.neeAtGlobalFeedback = it
    },
    intRow("options.lumina.nee_max_bounce", 0..LuminaConfig.MAX_NEE_BOUNCE, { LuminaConfig.neeMaxBounce }) { LuminaConfig.neeMaxBounce = it },

    sectionRow("options.lumina.section.surfaces"),
    decimalRow(
        "options.lumina.transparent_ior", LuminaConfig.MIN_TRANSPARENT_IOR..LuminaConfig.MAX_TRANSPARENT_IOR,
        { LuminaConfig.transparentIor }, fixed(2),
    ) {
        LuminaConfig.transparentIor = it
        resetHistory()
    },
    toggleRow("options.lumina.wet_surfaces", { LuminaConfig.wetSurfaces }) {
        LuminaConfig.wetSurfaces = it
        resetHistory()
    },
    intRow("options.lumina.rain_soak_minutes", LuminaConfig.MIN_RAIN_MINUTES..LuminaConfig.MAX_RAIN_SOAK_MINUTES, { LuminaConfig.rainSoakMinutes }, { "$it min" }) {
        LuminaConfig.rainSoakMinutes = it
    },
    intRow("options.lumina.rain_dry_minutes", LuminaConfig.MIN_RAIN_MINUTES..LuminaConfig.MAX_RAIN_DRY_MINUTES, { LuminaConfig.rainDryMinutes }, { "$it min" }) {
        LuminaConfig.rainDryMinutes = it
    },
    toggleRow("options.lumina.subsurface", { LuminaConfig.subsurface }) {
        LuminaConfig.subsurface = it
        resetHistory()
    },
    decimalRow(
        "options.lumina.subsurface_distance", LuminaConfig.MIN_SUBSURFACE_MEAN_FREE_PATH..LuminaConfig.MAX_SUBSURFACE_MEAN_FREE_PATH,
        { LuminaConfig.subsurfaceMeanFreePath }, { "${(it * 100).roundToInt()} cm" },
    ) {
        LuminaConfig.subsurfaceMeanFreePath = it
        resetHistory()
    },

    sectionRow("options.lumina.section.atmosphere"),
    toggleRow("options.lumina.tyndall_effect", { LuminaConfig.tyndallEffect }) {
        LuminaConfig.tyndallEffect = it
        resetHistory()
    },
    logRow(
        "options.lumina.tyndall_density", LuminaConfig.MIN_TYNDALL_DENSITY..LuminaConfig.MAX_TYNDALL_DENSITY,
        { LuminaConfig.tyndallDensity }, fixed(5, " /m"),
    ) {
        LuminaConfig.tyndallDensity = it
        resetHistory()
    },
    logRow(
        "options.lumina.water_tyndall_density", LuminaConfig.MIN_WATER_TYNDALL_DENSITY..LuminaConfig.MAX_WATER_TYNDALL_DENSITY,
        { LuminaConfig.waterTyndallDensity }, fixed(3, " /m"),
    ) {
        LuminaConfig.waterTyndallDensity = it
        resetHistory()
    },
)

/** Upper end of the reference-samples slider; the old options screen offered the same range. */
private const val REFERENCE_SAMPLES_SLIDER_MAX = 65536.0

class LuminaPanel : Screen(Component.translatable("options.lumina.title")) {
    private val rows = luminaRows() + if (Lumina.mcDlssLoaded) DLSSIntegration.panelRows() else emptyList()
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
        graphics.roundedRect(cardRight - PANEL_WIDTH, cardTop, cardRight, cardTop + lines.size * font.lineHeight + PAD * 2, PANEL)
        lines.forEachIndexed { i, line ->
            graphics.text(font, line, cardRight - PANEL_WIDTH + PAD, cardTop + PAD + i * font.lineHeight, TEXT_DIM, false)
        }
    }

    private fun drawRow(graphics: GuiGraphicsExtractor, row: PanelRow, top: Int, hovered: Boolean) {
        val textY = top + (ROW_HEIGHT - font.lineHeight) / 2 + 1
        if (row is PanelRow.Section) {
            graphics.text(font, row.label, left + PAD, top + SECTION_HEIGHT - font.lineHeight - 1, ACCENT, false)
            return
        }
        if (hovered) graphics.roundedRect(left + PAD / 2, top, right - PAD / 2, top + heightOf(row), HOVER)
        val value = when (row) {
            is PanelRow.Cycle -> "‹ ${row.value()} ›"
            is PanelRow.Slider -> row.value()
            else -> ""
        }
        val controlWidth = if (row is PanelRow.Toggle) SWITCH_HEIGHT * 2 else font.width(value)
        val label = font.plainSubstrByWidth(row.label.string, trackRight - trackLeft - controlWidth - PAD)
        graphics.text(font, label, left + PAD, textY, TEXT, false)
        graphics.text(font, value, right - PAD - font.width(value), textY, if (hovered) TEXT else TEXT_DIM, false)
        when (row) {
            is PanelRow.Toggle -> {
                val on = row.get()
                val switchRight = right - PAD
                val switchTop = top + (ROW_HEIGHT - SWITCH_HEIGHT) / 2
                val switchLeft = switchRight - SWITCH_HEIGHT * 2
                graphics.roundedRect(switchLeft, switchTop, switchRight, switchTop + SWITCH_HEIGHT, if (on) ACCENT else TRACK)
                val knobLeft = if (on) switchRight - SWITCH_HEIGHT + 2 else switchLeft + 2
                graphics.roundedRect(knobLeft, switchTop + 2, knobLeft + SWITCH_HEIGHT - 4, switchTop + SWITCH_HEIGHT - 2, if (on) KNOB_ON else TEXT_DIM)
            }
            is PanelRow.Slider -> {
                val trackY = top + SLIDER_HEIGHT - PAD / 2 - TRACK_THICKNESS
                val knobX = trackLeft + (row.position() * (trackRight - trackLeft)).roundToInt()
                graphics.fill(trackLeft, trackY, trackRight, trackY + TRACK_THICKNESS, TRACK)
                graphics.fill(trackLeft, trackY, knobX, trackY + TRACK_THICKNESS, ACCENT)
                graphics.roundedRect(knobX - TRACK_THICKNESS, trackY - TRACK_THICKNESS, knobX + TRACK_THICKNESS, trackY + TRACK_THICKNESS * 2, TEXT)
            }
            else -> Unit
        }
    }

    private fun slideTo(row: PanelRow.Slider, x: Double) =
        row.setPosition(((x - trackLeft) / (trackRight - trackLeft)).coerceIn(0.0, 1.0))

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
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
        val row = dragging ?: return super.mouseDragged(event, dragX, dragY)
        slideTo(row, event.x())
        return true
    }

    override fun mouseReleased(event: MouseButtonEvent): Boolean {
        dragging = null
        return super.mouseReleased(event)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        scroll = (scroll - (scrollY * ROW_HEIGHT).roundToInt()).coerceIn(0, maxOf(0, contentHeight - (listBottom - listTop)))
        return true
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (OPEN_KEY.matches(event)) {
            onClose()
            return true
        }
        return super.keyPressed(event)
    }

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

        private const val PANEL = 0xD8202024.toInt()
        private const val HOVER = 0x14FFFFFF
        private const val TRACK = 0x40FFFFFF
        private const val TEXT = 0xFFF2F2F2.toInt()
        private const val TEXT_DIM = 0xFFA0A4AA.toInt()
        private const val ACCENT = 0xFF60CDFF.toInt()
        private const val KNOB_ON = 0xFF101418.toInt()

        private val OPEN_KEY = KeyMapping(
            "key.lumina.panel", InputConstants.KEY_DELETE, KeyMapping.Category.register(Lumina.id("main")),
        )

        fun install() {
            KeyMappingHelper.registerKeyMapping(OPEN_KEY)
            ClientTickEvents.END_CLIENT_TICK.register { minecraft ->
                while (OPEN_KEY.consumeClick()) {
                    if (minecraft.gui.screen() == null && minecraft.level != null) minecraft.gui.setScreen(LuminaPanel())
                }
            }
        }
    }
}

private fun GuiGraphicsExtractor.roundedRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
    fill(x0 + 1, y0, x1 - 1, y1, color)
    fill(x0, y0 + 1, x0 + 1, y1 - 1, color)
    fill(x1 - 1, y0 + 1, x1, y1 - 1, color)
}

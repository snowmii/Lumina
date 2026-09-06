package me.snowmii.lumina

import me.snowmii.lumina.engine.accel.HardwareRaySupport
import net.minecraft.client.Minecraft
import net.minecraft.client.OptionInstance
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.options.OptionsSubScreen
import net.minecraft.network.chat.Component
import kotlin.math.roundToInt

@Suppress("MagicNumber")
class LuminaOptionsScreen(lastScreen: Screen) : OptionsSubScreen(
    lastScreen,
    Minecraft.getInstance().options,
    Component.translatable("options.lumina.title")
) {
    private val enabled = OptionInstance.createBoolean(
        "options.lumina.enabled", OptionInstance.noTooltip(), LuminaConfig.enabled,
    ) {
        LuminaConfig.enabled = it
        HardwareRaySupport.refreshEnabled()
        if (it) Lumina.luminaRenderer.refreshAccelRadius()
    }
    private val sunAzimuth = OptionInstance(
        "options.lumina.sun_azimuth", OptionInstance.noTooltip(),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.literal("${((value - 0.5) * 360.0).roundToInt()}°")) },
        OptionInstance.UnitDouble.INSTANCE,
        LuminaConfig.sunAzimuthOffsetDegrees / 360.0 + 0.5,
        { LuminaConfig.sunAzimuthOffsetDegrees = (it - 0.5) * 360.0 },
    )
    private val sunIntensity = OptionInstance(
        "options.lumina.sun_intensity", OptionInstance.noTooltip(),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.literal("${(value * 200.0).roundToInt() / 10.0}")) },
        OptionInstance.UnitDouble.INSTANCE,
        LuminaConfig.sunIntensityMultiplier / 20.0,
        { LuminaConfig.sunIntensityMultiplier = it * 20.0 },
    )
    private val sunDiskSize = OptionInstance(
        "options.lumina.sun_disk_size", OptionInstance.noTooltip(),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.literal("${((value * 9.9 + 0.1) * 10.0).roundToInt() / 10.0}°")) },
        OptionInstance.UnitDouble.INSTANCE,
        (LuminaConfig.sunDiskSizeDegrees - 0.1) / 9.9,
        { LuminaConfig.sunDiskSizeDegrees = it * 9.9 + 0.1 },
    )
    private val blockLightIntensity = intensityOption("options.lumina.block_light_intensity", LuminaConfig.blockLightIntensityMultiplier) { LuminaConfig.blockLightIntensityMultiplier = it }
    private val giverEnabled = OptionInstance.createBoolean(
        "options.lumina.giver_enabled", OptionInstance.noTooltip(), LuminaConfig.giverEnabled,
    ) { LuminaConfig.giverEnabled = it }
    private val takerMaxBounces = intOption(
        "options.lumina.taker_max_bounces", "options.lumina.taker_max_bounces.tooltip",
        LuminaConfig.MIN_TAKER_MAX_BOUNCES, LuminaConfig.MAX_TAKER_MAX_BOUNCES,
        LuminaConfig.takerMaxBounces,
    ) { LuminaConfig.takerMaxBounces = it }
    private val giverMaxBounces = intOption(
        "options.lumina.giver_max_bounces", "options.lumina.giver_max_bounces.tooltip",
        LuminaConfig.MIN_GIVER_MAX_BOUNCES, LuminaConfig.MAX_GIVER_MAX_BOUNCES,
        LuminaConfig.giverMaxBounces,
    ) { LuminaConfig.giverMaxBounces = it }
    private val hollowGlass = OptionInstance.createBoolean(
        "options.lumina.hollow_glass", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.hollow_glass.tooltip")
        ), LuminaConfig.hollowGlass,
    ) { LuminaConfig.hollowGlass = it }
    private val hwAccelSectionRadius = intOption(
        "options.lumina.hw_accel_section_radius", "options.lumina.hw_accel_section_radius.tooltip",
        LuminaConfig.MIN_ACCEL_SECTION_RADIUS, LuminaConfig.MAX_ACCEL_SECTION_RADIUS,
        LuminaConfig.accelSectionRadius,
    ) {
        LuminaConfig.hwAccelSectionRadius = it
        Lumina.luminaRenderer.refreshAccelRadius()
    }
    private val sunSkylightThreshold = intOption(
        "options.lumina.sun_skylight_threshold", "options.lumina.sun_skylight_threshold.tooltip",
        LuminaConfig.MIN_SUN_SKYLIGHT_THRESHOLD, LuminaConfig.MAX_SUN_SKYLIGHT_THRESHOLD,
        LuminaConfig.sunSkylightThreshold,
    ) { LuminaConfig.sunSkylightThreshold = it }

    override fun addOptions() {
        checkNotNull(list).apply {
            addBig(enabled)
            addBig(sunAzimuth)
            addBig(sunIntensity)
            addBig(sunDiskSize)
            addBig(blockLightIntensity)
            addBig(giverEnabled)
            addBig(takerMaxBounces)
            addBig(giverMaxBounces)
            addBig(hollowGlass)
            addBig(sunSkylightThreshold)
            addBig(hwAccelSectionRadius)
        }
    }

    override fun removed() {
        LuminaConfig.saveConfig()
        super.removed()
    }

    private fun intOption(
        key: String,
        tooltip: String,
        min: Int,
        max: Int,
        initial: Int,
        setter: (Int) -> Unit,
    ) = OptionInstance(
        key,
        OptionInstance.cachedConstantTooltip(Component.translatable(tooltip)),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(min, max),
        initial.coerceIn(min, max),
        setter,
    )

    private fun intensityOption(key: String, initial: Double, setter: (Double) -> Unit) = OptionInstance(
        key,
        OptionInstance.noTooltip(),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.literal("${((value * 19.9 + 0.1) * 20.0).roundToInt() / 10.0}")) },
        OptionInstance.UnitDouble.INSTANCE,
        (initial - 0.1) / 19.9,
        { setter(it * 19.9 + 0.1) },
    )
}

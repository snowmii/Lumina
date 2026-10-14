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
    private val dynamicGeometryTracing = OptionInstance.createBoolean(
        "options.lumina.dynamic_geometry", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.dynamic_geometry.tooltip")
        ), LuminaConfig.dynamicGeometryTracing,
    ) {
        LuminaConfig.dynamicGeometryTracing = it
        if (!it) {
            me.snowmii.lumina.engine.geometry.DynamicGeometryCapture.clearFrame()
            me.snowmii.lumina.engine.material.DynamicRayTextures.clear()
        }
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val autoExposure = OptionInstance.createBoolean(
        "options.lumina.auto_exposure", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.auto_exposure.tooltip")
        ), LuminaConfig.autoExposure,
    ) {
        LuminaConfig.autoExposure = it
    }
    private val exposureCompensation = OptionInstance(
        "options.lumina.exposure_compensation",
        OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.exposure_compensation.tooltip")
        ),
        { caption, value ->
            val ev = value / 10.0
            val prefix = if (ev > 0.0) "+" else ""
            Component.translatable("options.generic_value", caption, Component.literal(String.format(java.util.Locale.ROOT, "%s%.1f EV", prefix, ev)))
        },
        OptionInstance.IntRange((LuminaConfig.MIN_EXPOSURE_COMPENSATION * 10).toInt(), (LuminaConfig.MAX_EXPOSURE_COMPENSATION * 10).toInt()),
        (LuminaConfig.exposureCompensation * 10).roundToInt(),
        { LuminaConfig.exposureCompensation = it / 10.0 },
    )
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
    private val relief = OptionInstance.createBoolean(
        "options.lumina.relief", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.relief.tooltip")
        ), LuminaConfig.reliefEnabled,
    ) {
        LuminaConfig.reliefEnabled = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val pbrDepth = OptionInstance(
        "options.lumina.pbr_depth", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.pbr_depth.tooltip")
        ),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.literal("${value / 4.0}x")) },
        OptionInstance.IntRange(0, (LuminaConfig.MAX_PBR_DEPTH_MULTIPLIER * 4).toInt()),
        (LuminaConfig.pbrDepthMultiplier * 4).roundToInt(),
        {
            LuminaConfig.pbrDepthMultiplier = it / 4.0
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val takerMaxBounces = intOption(
        "options.lumina.taker_max_bounces", "options.lumina.taker_max_bounces.tooltip",
        LuminaConfig.MIN_TAKER_MAX_BOUNCES, LuminaConfig.MAX_TAKER_MAX_BOUNCES,
        LuminaConfig.takerMaxBounces,
    ) { LuminaConfig.takerMaxBounces = it }
    private val takerSamplesPerPixel = intOption(
        "options.lumina.taker_samples_per_pixel", "options.lumina.taker_samples_per_pixel.tooltip",
        LuminaConfig.MIN_TAKER_SAMPLES, LuminaConfig.MAX_TAKER_SAMPLES, LuminaConfig.takerSamplesPerPixel,
    ) {
        LuminaConfig.takerSamplesPerPixel = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val checkerboardGi = OptionInstance.createBoolean(
        "options.lumina.checkerboard_gi", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.checkerboard_gi.tooltip")
        ), LuminaConfig.checkerboardGi,
    ) {
        LuminaConfig.checkerboardGi = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val halfResolutionBounces = OptionInstance.createBoolean(
        "options.lumina.half_resolution_bounces", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.half_resolution_bounces.tooltip")
        ), LuminaConfig.halfResolutionBounces,
    ) {
        LuminaConfig.halfResolutionBounces = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val russianRoulette = OptionInstance.createBoolean(
        "options.lumina.russian_roulette", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.russian_roulette.tooltip")
        ), LuminaConfig.russianRoulette,
    ) {
        LuminaConfig.russianRoulette = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val mipBias = toggle("options.lumina.mip_bias", LuminaConfig.mipBias) {
        LuminaConfig.mipBias = it
    }
    private val learnedLightSampling = OptionInstance.createBoolean(
        "options.lumina.learned_light_sampling", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.learned_light_sampling.tooltip")
        ), LuminaConfig.learnedLightSampling,
    ) {
        LuminaConfig.learnedLightSampling = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val surfaceNee = toggle("options.lumina.surface_nee", LuminaConfig.surfaceNee) {
        LuminaConfig.surfaceNee = it
    }
    private val neeCandidates = intOption(
        "options.lumina.nee_candidates", "options.lumina.nee_candidates.tooltip", 1, 8, LuminaConfig.neeCandidates,
    ) { LuminaConfig.neeCandidates = it }
    private val surfaceNeeDepth = intOption(
        "options.lumina.surface_nee_depth", "options.lumina.surface_nee_depth.tooltip", 0, 15,
        LuminaConfig.surfaceNeeDepth,
    ) { LuminaConfig.surfaceNeeDepth = it }
    private val oneRayBounces = OptionInstance.createBoolean(
        "options.lumina.one_ray_bounces", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.one_ray_bounces.tooltip")
        ), LuminaConfig.oneRayBounces,
    ) {
        LuminaConfig.oneRayBounces = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val learnedListShare = intOption(
        "options.lumina.learned_list_share", "options.lumina.learned_list_share.tooltip", 0, 100,
        LuminaConfig.learnedListShare,
    ) { LuminaConfig.learnedListShare = it }
    private val learnedSunShare = intOption(
        "options.lumina.learned_sun_share", "options.lumina.learned_sun_share.tooltip", 0, 100,
        LuminaConfig.learnedSunShare,
    ) { LuminaConfig.learnedSunShare = it }
    private val learnedLightDepth = intOption(
        "options.lumina.learned_light_depth", "options.lumina.learned_light_depth.tooltip", 0, 8,
        LuminaConfig.learnedLightDepth,
    ) { LuminaConfig.learnedLightDepth = it }
    private val learnedCellLists = toggle("options.lumina.learned_cell_lists", LuminaConfig.learnedCellLists) {
        LuminaConfig.learnedCellLists = it
    }
    private val oneRayContinue = intOption(
        "options.lumina.one_ray_continue", "options.lumina.one_ray_continue.tooltip", 5, 95,
        LuminaConfig.oneRayContinue,
    ) { LuminaConfig.oneRayContinue = it }
    private val neeFirstContinuation = toggle("options.lumina.nee_first_continuation", LuminaConfig.neeFirstContinuation) {
        LuminaConfig.neeFirstContinuation = it
    }
    private val sharedLightPick = intOption(
        "options.lumina.shared_light_pick", "options.lumina.shared_light_pick.tooltip", 0, 3,
        LuminaConfig.sharedLightPick,
    ) { LuminaConfig.sharedLightPick = it }

    private val worldPrimaryLists = toggle("options.lumina.world_primary_lists", LuminaConfig.worldPrimaryLists) {
        LuminaConfig.worldPrimaryLists = it
    }

    private val fireflyFilter = intOption(
        "options.lumina.firefly_filter", "options.lumina.firefly_filter.tooltip", 0, 10000, LuminaConfig.fireflyFilter,
    ) {
        LuminaConfig.fireflyFilter = it
        Lumina.luminaRenderer.requestHistoryReset()
    }

    private fun toggle(key: String, initial: Boolean, setter: (Boolean) -> Unit) = OptionInstance.createBoolean(
        key, OptionInstance.cachedConstantTooltip(Component.translatable("$key.tooltip")), initial,
    ) {
        setter(it)
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val transparentIor = OptionInstance(
        "options.lumina.transparent_ior", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.transparent_ior.tooltip")
        ),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.literal(String.format(java.util.Locale.ROOT, "%.2f", value / 100.0))) },
        OptionInstance.IntRange((LuminaConfig.MIN_TRANSPARENT_IOR * 100).toInt(), (LuminaConfig.MAX_TRANSPARENT_IOR * 100).toInt()),
        (LuminaConfig.transparentIor * 100).roundToInt(),
        {
            LuminaConfig.transparentIor = it / 100.0
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val hwAccelSectionRadius = intOption(
        "options.lumina.hw_accel_section_radius", "options.lumina.hw_accel_section_radius.tooltip",
        LuminaConfig.MIN_ACCEL_SECTION_RADIUS, LuminaConfig.MAX_ACCEL_SECTION_RADIUS,
        LuminaConfig.accelSectionRadius,
    ) {
        LuminaConfig.hwAccelSectionRadius = it
        Lumina.luminaRenderer.refreshAccelRadius()
    }

    override fun addOptions() {
        checkNotNull(list).apply {
            addBig(enabled)
            addBig(dynamicGeometryTracing)
            addBig(autoExposure)
            addBig(exposureCompensation)
            addBig(sunAzimuth)
            addBig(sunIntensity)
            addBig(sunDiskSize)
            addBig(blockLightIntensity)
            addBig(relief)
            addBig(pbrDepth)
            addBig(takerMaxBounces)
            addBig(takerSamplesPerPixel)
            addBig(checkerboardGi)
            addBig(halfResolutionBounces)
            addBig(russianRoulette)
            addBig(fireflyFilter)
            addBig(mipBias)
            addBig(learnedLightSampling)
            addBig(surfaceNee)
            addBig(surfaceNeeDepth)
            addBig(neeCandidates)
            addBig(learnedListShare)
            addBig(learnedSunShare)
            addBig(learnedLightDepth)
            addBig(learnedCellLists)
            addBig(worldPrimaryLists)
            addBig(sharedLightPick)
            addBig(neeFirstContinuation)
            addBig(oneRayBounces)
            addBig(oneRayContinue)
            addBig(transparentIor)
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

package me.snowmii.lumina

import com.mojang.serialization.Codec
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.TonemapOperator
import net.minecraft.client.Minecraft
import net.minecraft.client.OptionInstance
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.options.OptionsSubScreen
import net.minecraft.network.chat.Component
import kotlin.math.log10
import kotlin.math.pow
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
        if (Lumina.mcDlssLoaded) DLSSIntegration.updateReferenceMode()
        HardwareRaySupport.refreshEnabled()
    }
    private val floatingTextMode = OptionInstance(
        "options.lumina.floating_text",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.floating_text.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.translatable(value.translationKey)) },
        OptionInstance.Enum(FloatingTextMode.entries, Codec.STRING.xmap(FloatingTextMode::byId, FloatingTextMode::id)),
        LuminaConfig.floatingTextMode,
        { mode ->
            LuminaConfig.floatingTextMode = mode
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val selfMode = OptionInstance(
        "options.lumina.self",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.self.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.translatable(value.translationKey)) },
        OptionInstance.Enum(SelfMode.entries, Codec.STRING.xmap(SelfMode::byId, SelfMode::id)),
        LuminaConfig.selfMode,
        { mode ->
            LuminaConfig.selfMode = mode
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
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
    private val tonemapOperatorOption = OptionInstance(
        "options.lumina.tonemap_operator",
        OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.tonemap_operator.tooltip")
        ),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.translatable(value.translationKey)) },
        OptionInstance.Enum(
            TonemapOperator.entries,
            Codec.STRING.xmap(TonemapOperator::byId, TonemapOperator::id)
        ),
        LuminaConfig.tonemapOperator,
        {
            LuminaConfig.tonemapOperator = it
            if (Lumina.mcDlssLoaded) {
                DLSSIntegration.updateTonemapOperator(it.ordinal)
            }
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val sunAzimuth = OptionInstance(
        "options.lumina.sun_azimuth", OptionInstance.noTooltip(),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.literal("${((value - 0.5) * 360.0).roundToInt()}°")) },
        OptionInstance.UnitDouble.INSTANCE,
        LuminaConfig.sunAzimuthOffsetDegrees / 360.0 + 0.5,
        { LuminaConfig.sunAzimuthOffsetDegrees = (it - 0.5) * 360.0 },
    )
    private val sunIntensity = decimalOption(
        "options.lumina.sun_intensity",
        LuminaConfig.MIN_SUN_INTENSITY..LuminaConfig.MAX_SUN_INTENSITY,
        LuminaConfig.sunIntensityMultiplier,
    ) { LuminaConfig.sunIntensityMultiplier = it }
    private val sunDiskSize = decimalOption(
        "options.lumina.sun_disk_size",
        LuminaConfig.MIN_SUN_DISK_SIZE_DEGREES..LuminaConfig.MAX_SUN_DISK_SIZE_DEGREES,
        LuminaConfig.sunDiskSizeDegrees,
        suffix = "°",
    ) { LuminaConfig.sunDiskSizeDegrees = it }
    private val blockLightIntensity = decimalOption(
        "options.lumina.block_light_intensity",
        LuminaConfig.MIN_BLOCK_LIGHT_INTENSITY..LuminaConfig.MAX_BLOCK_LIGHT_INTENSITY,
        LuminaConfig.blockLightIntensityMultiplier,
    ) { LuminaConfig.blockLightIntensityMultiplier = it }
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
    private val diffuseMaxBounces = intOption(
        "options.lumina.diffuse_max_bounces", "options.lumina.diffuse_max_bounces.tooltip", 0, 16,
        LuminaConfig.diffuseMaxBounces,
    ) { LuminaConfig.diffuseMaxBounces = it }
    private val neeAt = toggle("options.lumina.nee_at", LuminaConfig.neeAt) { LuminaConfig.neeAt = it }
    private val referenceMode = toggle("options.lumina.reference_mode", LuminaConfig.referenceMode) {
        LuminaConfig.referenceMode = it
        me.snowmii.lumina.engine.gi.HardwarePathTracer.resetReference()
    }
    private val referenceSamples = intOption(
        "options.lumina.reference_samples", "options.lumina.reference_samples.tooltip", 1, 65536,
        LuminaConfig.referenceSamples,
    ) {
        LuminaConfig.referenceSamples = it
        me.snowmii.lumina.engine.gi.HardwarePathTracer.resetReference()
    }
    private val neeAtCandidates = intOption(
        "options.lumina.nee_at_candidates", "options.lumina.nee_at_candidates.tooltip", 1, 32, LuminaConfig.neeAtCandidates,
    ) { LuminaConfig.neeAtCandidates = it }
    private val neeAtLocalShare = intOption(
        "options.lumina.nee_at_local_share", "options.lumina.nee_at_local_share.tooltip", 0, 100, LuminaConfig.neeAtLocalShare,
    ) { LuminaConfig.neeAtLocalShare = it }
    private val neeAtGlobalFeedback = intOption(
        "options.lumina.nee_at_global_feedback", "options.lumina.nee_at_global_feedback.tooltip", 0, 95, LuminaConfig.neeAtGlobalFeedback,
    ) { LuminaConfig.neeAtGlobalFeedback = it }
    private val neeMaxBounce = intOption(
        "options.lumina.nee_max_bounce", "options.lumina.nee_max_bounce.tooltip", 0, LuminaConfig.MAX_NEE_BOUNCE, LuminaConfig.neeMaxBounce,
    ) { LuminaConfig.neeMaxBounce = it }
    private val russianRoulette = OptionInstance.createBoolean(
        "options.lumina.russian_roulette", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.russian_roulette.tooltip")
        ), LuminaConfig.russianRoulette,
    ) {
        LuminaConfig.russianRoulette = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val reflectionGuides = OptionInstance(
        "options.lumina.reflection_guides",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.reflection_guides.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, Component.translatable(value.translationKey)) },
        OptionInstance.Enum(ReflectionGuideMode.entries, Codec.STRING.xmap(ReflectionGuideMode::byId, ReflectionGuideMode::id)),
        LuminaConfig.reflectionGuides,
        { mode ->
            LuminaConfig.reflectionGuides = mode
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val wetSurfaces = toggle("options.lumina.wet_surfaces", LuminaConfig.wetSurfaces) {
        LuminaConfig.wetSurfaces = it
    }
    private val rainSoakMinutes = intOption(
        "options.lumina.rain_soak_minutes", "options.lumina.rain_soak_minutes.tooltip",
        LuminaConfig.MIN_RAIN_MINUTES, LuminaConfig.MAX_RAIN_SOAK_MINUTES, LuminaConfig.rainSoakMinutes,
    ) { LuminaConfig.rainSoakMinutes = it }
    private val rainDryMinutes = intOption(
        "options.lumina.rain_dry_minutes", "options.lumina.rain_dry_minutes.tooltip",
        LuminaConfig.MIN_RAIN_MINUTES, LuminaConfig.MAX_RAIN_DRY_MINUTES, LuminaConfig.rainDryMinutes,
    ) { LuminaConfig.rainDryMinutes = it }
    private val subsurface = toggle("options.lumina.subsurface", LuminaConfig.subsurface) {
        LuminaConfig.subsurface = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val subsurfaceDistance = OptionInstance(
        "options.lumina.subsurface_distance",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.subsurface_distance.tooltip")),
        { caption, cm -> Component.translatable("options.generic_value", caption, Component.literal("$cm cm")) },
        OptionInstance.IntRange(
            (LuminaConfig.MIN_SUBSURFACE_MEAN_FREE_PATH * 100).roundToInt(),
            (LuminaConfig.MAX_SUBSURFACE_MEAN_FREE_PATH * 100).roundToInt(),
        ),
        (LuminaConfig.subsurfaceMeanFreePath * 100).roundToInt(),
        {
            LuminaConfig.subsurfaceMeanFreePath = it / 100.0
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val tyndallEffect = toggle("options.lumina.tyndall_effect", LuminaConfig.tyndallEffect) {
        LuminaConfig.tyndallEffect = it
        Lumina.luminaRenderer.requestHistoryReset()
    }
    private val airDensityLogMin = log10(LuminaConfig.MIN_TYNDALL_DENSITY)
    private val airDensityLogStep = (log10(LuminaConfig.MAX_TYNDALL_DENSITY) - airDensityLogMin) / 100

    private fun airDensityForStep(step: Int) = 10.0.pow(airDensityLogMin + step * airDensityLogStep)

    private val tyndallDensity = OptionInstance(
        "options.lumina.tyndall_density", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.tyndall_density.tooltip")
        ),
        { caption, value ->
            val density = String.format(java.util.Locale.ROOT, "%.7f", airDensityForStep(value)).trimEnd('0')
            Component.translatable("options.generic_value", caption, Component.literal("$density /m"))
        },
        OptionInstance.IntRange(0, 100),
        ((log10(LuminaConfig.tyndallDensity) - airDensityLogMin) / airDensityLogStep).roundToInt().coerceIn(0, 100),
        {
            LuminaConfig.tyndallDensity = airDensityForStep(it)
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val waterTyndallDensity = OptionInstance(
        "options.lumina.water_tyndall_density", OptionInstance.cachedConstantTooltip(
            Component.translatable("options.lumina.water_tyndall_density.tooltip")
        ),
        { caption, value ->
            val density = 10.0.pow(-2.5 + value * 0.022)
            val formatted = String.format(java.util.Locale.ROOT, "%.4f /m", density)
            Component.translatable("options.generic_value", caption, Component.literal(formatted))
        },
        OptionInstance.IntRange(0, 100),
        ((log10(LuminaConfig.waterTyndallDensity) + 2.5) / 0.022).roundToInt().coerceIn(0, 100),
        {
            LuminaConfig.waterTyndallDensity = 10.0.pow(-2.5 + it * 0.022)
            Lumina.luminaRenderer.requestHistoryReset()
        },
    )
    private val sharc = toggle("options.lumina.sharc", LuminaConfig.sharc) { LuminaConfig.sharc = it }
    private val mipBias = toggle("options.lumina.mip_bias", LuminaConfig.mipBias) {
        LuminaConfig.mipBias = it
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

    override fun addOptions() {
        checkNotNull(list).apply {
            addBig(enabled)
            addBig(floatingTextMode)
            addBig(selfMode)
            addBig(referenceMode)
            addBig(referenceSamples)
            addBig(autoExposure)
            addBig(exposureCompensation)
            addBig(tonemapOperatorOption)
            addBig(wetSurfaces)
            addBig(rainSoakMinutes)
            addBig(rainDryMinutes)
            addBig(subsurface)
            addBig(subsurfaceDistance)
            addBig(tyndallEffect)
            addBig(tyndallDensity)
            addBig(waterTyndallDensity)
            addBig(sunAzimuth)
            addBig(sunIntensity)
            addBig(sunDiskSize)
            addBig(blockLightIntensity)
            addBig(takerMaxBounces)
            addBig(diffuseMaxBounces)
            addBig(takerSamplesPerPixel)
            addBig(neeAt)
            addBig(neeAtCandidates)
            addBig(neeAtLocalShare)
            addBig(neeAtGlobalFeedback)
            addBig(neeMaxBounce)
            addBig(russianRoulette)
            addBig(reflectionGuides)
            addBig(sharc)
            addBig(mipBias)
            addBig(transparentIor)
        }
    }

    override fun removed() {
        LuminaConfig.saveConfig()
        HardwarePathTracer.precompileForConfig()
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

    private fun decimalOption(
        key: String,
        range: ClosedFloatingPointRange<Double>,
        initial: Double,
        suffix: String = "",
        setter: (Double) -> Unit,
    ): OptionInstance<Double> {
        val min = range.start
        val span = range.endInclusive - min
        fun sliderValue(position: Double) = min + position * span
        return OptionInstance(
            key,
            OptionInstance.noTooltip(),
            { caption, position ->
                val displayValue = (sliderValue(position) * 10.0).roundToInt() / 10.0
                Component.translatable("options.generic_value", caption, Component.literal("$displayValue$suffix"))
            },
            OptionInstance.UnitDouble.INSTANCE,
            (initial.coerceIn(range) - min) / span,
            { setter(sliderValue(it)) },
        )
    }
}

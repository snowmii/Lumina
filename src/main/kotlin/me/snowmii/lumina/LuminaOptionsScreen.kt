package me.snowmii.lumina
import me.snowmii.lumina.engine.*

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
    private val sunAzimuth = OptionInstance(
        "options.lumina.sun_azimuth",
        OptionInstance.noTooltip(),
        { caption, value ->
            Component.translatable(
                "options.generic_value",
                caption,
                Component.literal("${((value - 0.5) * 360.0).roundToInt()}\u00b0")
            )
        },
        OptionInstance.UnitDouble.INSTANCE,
        LuminaConfig.sunAzimuthOffsetDegrees / 360.0 + 0.5,
        { LuminaConfig.sunAzimuthOffsetDegrees = (it - 0.5) * 360.0 }
    )
    private val sunIntensity = OptionInstance(
        "options.lumina.sun_intensity",
        OptionInstance.noTooltip(),
        { caption, value ->
            Component.translatable(
                "options.generic_value",
                caption,
                Component.literal("${((value * 19.9 + 0.1) * 20.0).roundToInt() / 10.0}")
            )
        },
        OptionInstance.UnitDouble.INSTANCE,
        (LuminaConfig.sunIntensityMultiplier - 0.1) / 19.9,
        { LuminaConfig.sunIntensityMultiplier = it * 19.9 + 0.1 }
    )
    private val blockLightIntensity = OptionInstance(
        "options.lumina.block_light_intensity",
        OptionInstance.noTooltip(),
        { caption, value ->
            Component.translatable(
                "options.generic_value",
                caption,
                Component.literal("${((value * 19.9 + 0.1) * 20.0).roundToInt() / 10.0}")
            )
        },
        OptionInstance.UnitDouble.INSTANCE,
        (LuminaConfig.blockLightIntensityMultiplier - 0.1) / 19.9,
        { LuminaConfig.blockLightIntensityMultiplier = it * 19.9 + 0.1 }
    )
    private val sunRayMode = rayModeOption("options.lumina.sun_ray_mode", { LuminaConfig.sunRayMode }) {
        LuminaConfig.sunRayMode = it
        HardwareRaySupport.refreshEnabled()
    }
    private val emissiveRayMode = rayModeOption("options.lumina.emissive_ray_mode", { LuminaConfig.emissiveRayMode }) {
        LuminaConfig.emissiveRayMode = it
        HardwareRaySupport.refreshEnabled()
    }
    private val ambientRayMode = OptionInstance.createBoolean(
        "options.lumina.ambient_ray_mode",
        OptionInstance.noTooltip(),
        LuminaConfig.ambientRayMode == RayPassMode.HARDWARE,
    ) { enabled ->
        LuminaConfig.ambientRayMode = if (enabled) RayPassMode.HARDWARE else RayPassMode.OFF
        HardwareRaySupport.refreshEnabled()
    }
    private val ambientMaxBlocks = OptionInstance(
        "options.lumina.ambient_max_blocks",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.ambient_max_blocks.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(1, 256),
        LuminaConfig.ambientMaxBlocks.coerceIn(1, 256),
        { LuminaConfig.ambientMaxBlocks = it }
    )
    private val hwAccelSectionRadius = OptionInstance(
        "options.lumina.hw_accel_section_radius",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.hw_accel_section_radius.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(1, 16),
        LuminaConfig.hwAccelSectionRadius.coerceIn(1, 16),
        {
            LuminaConfig.hwAccelSectionRadius = it
            Lumina.luminaRenderer.refreshAccelRadius()
        }
    )
    private val raysPerPixel = OptionInstance(
        "options.lumina.rays_per_pixel",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.rays_per_pixel.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(1, 16),
        LuminaConfig.raysPerPixel.coerceIn(1, 16),
        { LuminaConfig.raysPerPixel = it }
    )
    private val lightReguess = OptionInstance(
        "options.lumina.light_reguess",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.light_reguess.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(0, 8),
        LuminaConfig.lightReguess.coerceIn(0, 8),
        { LuminaConfig.lightReguess = it }
    )
    private val radianceCacheMaxAge = OptionInstance(
        "options.lumina.radiance_cache_max_age",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.radiance_cache_max_age.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(2, 600),
        LuminaConfig.radianceCacheMaxAgeFrames.coerceIn(2, 600),
        { LuminaConfig.radianceCacheMaxAgeFrames = it }
    )

    override fun addOptions() {
        list!!.addBig(sunAzimuth)
        list!!.addBig(sunIntensity)
        list!!.addBig(blockLightIntensity)
        list!!.addBig(sunRayMode)
        list!!.addBig(emissiveRayMode)
        list!!.addBig(ambientRayMode)
        list!!.addBig(ambientMaxBlocks)
        list!!.addBig(hwAccelSectionRadius)
        list!!.addBig(raysPerPixel)
        list!!.addBig(lightReguess)
        list!!.addBig(radianceCacheMaxAge)
    }

    override fun removed() {
        LuminaConfig.saveConfig()
        super.removed()
    }

    private fun rayModeOption(
        key: String,
        getter: () -> RayPassMode,
        setter: (RayPassMode) -> Unit,
    ): OptionInstance<Int> = OptionInstance(
        key,
        OptionInstance.noTooltip(),
        { caption, value ->
            val mode = RayPassMode.fromOrdinal(value)
            Component.translatable(
                "options.generic_value",
                caption,
                Component.translatable("options.lumina.ray_mode.${mode.name.lowercase()}")
            )
        },
        OptionInstance.IntRange(0, 2),
        getter().ordinal,
        { setter(RayPassMode.fromOrdinal(it)) }
    )
}

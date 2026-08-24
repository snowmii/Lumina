package me.snowmii.lumina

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
        Lumina.sunAzimuthOffsetDegrees / 360.0 + 0.5,
        { Lumina.sunAzimuthOffsetDegrees = (it - 0.5) * 360.0 }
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
        (Lumina.sunIntensityMultiplier - 0.1) / 19.9,
        { Lumina.sunIntensityMultiplier = it * 19.9 + 0.1 }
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
        (Lumina.blockLightIntensityMultiplier - 0.1) / 19.9,
        { Lumina.blockLightIntensityMultiplier = it * 19.9 + 0.1 }
    )
    private val sunRayMode = rayModeOption("options.lumina.sun_ray_mode", { Lumina.sunRayMode }) {
        Lumina.sunRayMode = it
        HardwareRaySupport.refreshEnabled()
    }
    private val emissiveRayMode = rayModeOption("options.lumina.emissive_ray_mode", { Lumina.emissiveRayMode }) {
        Lumina.emissiveRayMode = it
        HardwareRaySupport.refreshEnabled()
    }
    private val ambientRayMode = OptionInstance.createBoolean(
        "options.lumina.ambient_ray_mode",
        OptionInstance.noTooltip(),
        Lumina.ambientRayMode == RayPassMode.HARDWARE,
    ) { enabled ->
        Lumina.ambientRayMode = if (enabled) RayPassMode.HARDWARE else RayPassMode.OFF
        HardwareRaySupport.refreshEnabled()
    }
    private val ambientMaxBlocks = OptionInstance(
        "options.lumina.ambient_max_blocks",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.ambient_max_blocks.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(1, 256),
        Lumina.ambientMaxBlocks.coerceIn(1, 256),
        { Lumina.ambientMaxBlocks = it }
    )
    private val hwAccelSectionRadius = OptionInstance(
        "options.lumina.hw_accel_section_radius",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.hw_accel_section_radius.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(1, 16),
        Lumina.hwAccelSectionRadius.coerceIn(1, 16),
        {
            Lumina.hwAccelSectionRadius = it
            Lumina.luminaRenderer.refreshAccelRadius()
        }
    )
    private val temporalAccumulation = OptionInstance.createBoolean(
        "options.lumina.temporal_accumulation",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.temporal_accumulation.tooltip")),
        Lumina.temporalAccumulation,
    ) { enabled ->
        Lumina.temporalAccumulation = enabled
        if (enabled) Lumina.disableDlssForAccumulation()
    }
    private val raysPerPixel = OptionInstance(
        "options.lumina.rays_per_pixel",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.rays_per_pixel.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(1, 16),
        Lumina.raysPerPixel.coerceIn(1, 16),
        { Lumina.raysPerPixel = it }
    )
    private val lightReguess = OptionInstance(
        "options.lumina.light_reguess",
        OptionInstance.cachedConstantTooltip(Component.translatable("options.lumina.light_reguess.tooltip")),
        { caption, value -> Component.translatable("options.generic_value", caption, value) },
        OptionInstance.IntRange(0, 8),
        Lumina.lightReguess.coerceIn(0, 8),
        { Lumina.lightReguess = it }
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
        list!!.addBig(temporalAccumulation)
        list!!.addBig(lightReguess)
    }

    override fun removed() {
        Lumina.saveConfig()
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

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
    private val hardwareRayTracing = OptionInstance.createBoolean(
        "options.lumina.hardware_ray_tracing",
        OptionInstance.noTooltip(),
        Lumina.hardwareRayTracing,
    ) { enabled ->
        Lumina.hardwareRayTracing = enabled
        HardwareRaySupport.refreshEnabled()
    }
    private val temporalAccumulation = OptionInstance.createBoolean(
        "options.lumina.temporal_accumulation",
        OptionInstance.noTooltip(),
        Lumina.temporalAccumulation,
    ) { enabled ->
        Lumina.temporalAccumulation = enabled
        if (enabled) Lumina.disableDlssForAccumulation()
    }
    private val raysPerPixel = OptionInstance(
        "options.lumina.rays_per_pixel",
        OptionInstance.noTooltip(),
        { caption, value ->
            Component.translatable("options.generic_value", caption, value)
        },
        OptionInstance.IntRange(1, 16),
        Lumina.raysPerPixel.coerceIn(1, 16),
        { Lumina.raysPerPixel = it }
    )
    private val lightReguess = OptionInstance.createBoolean(
        "options.lumina.light_reguess",
        OptionInstance.noTooltip(),
        Lumina.lightReguess,
    ) { enabled ->
        Lumina.lightReguess = enabled
    }

    override fun addOptions() {
        list!!.addBig(sunAzimuth)
        list!!.addBig(sunIntensity)
        list!!.addBig(blockLightIntensity)
        list!!.addBig(raysPerPixel)
        list!!.addBig(hardwareRayTracing)
        list!!.addBig(temporalAccumulation)
        list!!.addBig(lightReguess)
    }

    override fun removed() {
        Lumina.saveConfig()
        super.removed()
    }
}

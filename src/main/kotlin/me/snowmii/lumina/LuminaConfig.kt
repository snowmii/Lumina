package me.snowmii.lumina

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.TonemapOperator
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Files

enum class FloatingTextMode(val id: String) {
    RASTERIZED("rasterized"),
    RAYTRACED("raytraced");

    val translationKey: String get() = "options.lumina.floating_text.$id"

    companion object {
        fun byId(id: String?): FloatingTextMode = entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: RASTERIZED
    }
}

enum class SelfMode(val id: String) {
    HIDDEN("hidden"),
    LIGHTING_ONLY("lighting_only"),
    FULL("full");

    val translationKey: String get() = "options.lumina.self.$id"

    companion object {
        fun byId(id: String?): SelfMode = entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: LIGHTING_ONLY
    }
}

/** How glass and water reflections are traced and guided for DLSS-RR; see docs/stable-reflection-guides.md. */
enum class ReflectionGuideMode(val id: String, val shadeAlways: Boolean, val guideRays: Boolean) {
    ALWAYS("always", shadeAlways = true, guideRays = true),
    STABLE("stable", shadeAlways = false, guideRays = true),
    FRESNEL("fresnel", shadeAlways = false, guideRays = false);

    val translationKey: String get() = "options.lumina.reflection_guides.$id"

    companion object {
        fun byId(id: String?): ReflectionGuideMode = entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: STABLE
    }
}

private const val FLOATING_TEXT_MODE = "floatingTextMode"
private const val SELF_MODE = "selfMode"

internal var JsonObject.floatingTextMode: FloatingTextMode
    get() = FloatingTextMode.byId(stringProperty(FLOATING_TEXT_MODE))
    set(value) { addProperty(FLOATING_TEXT_MODE, value.id) }

internal var JsonObject.selfMode: SelfMode
    get() = SelfMode.byId(stringProperty(SELF_MODE))
    set(value) { addProperty(SELF_MODE, value.id) }

private fun JsonObject.stringProperty(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

object LuminaConfig {
    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")

    const val MIN_SUN_AZIMUTH_DEGREES = -180.0
    const val MAX_SUN_AZIMUTH_DEGREES = 180.0
    const val MIN_SUN_INTENSITY = 0.0
    const val MAX_SUN_INTENSITY = 4.0
    const val MIN_SUN_DISK_SIZE_DEGREES = 0.1
    const val MAX_SUN_DISK_SIZE_DEGREES = 4.0
    const val MIN_BLOCK_LIGHT_INTENSITY = 0.1
    const val MAX_BLOCK_LIGHT_INTENSITY = 4.0
    const val MIN_TAKER_MAX_BOUNCES = 0
    const val MAX_TAKER_MAX_BOUNCES = 16
    const val MIN_TAKER_SAMPLES = 1
    const val MAX_TAKER_SAMPLES = 16
    const val MAX_NEE_BOUNCE = 3
    const val MAX_NEE_AT_CANDIDATES = 32
    const val MAX_NEE_AT_GLOBAL_FEEDBACK = 95
    const val DEFAULT_TAKER_SAMPLES = 1
    const val DEFAULT_TRANSPARENT_IOR = 1.5
    const val MIN_TRANSPARENT_IOR = 1.0
    const val MAX_TRANSPARENT_IOR = 3.0
    const val TYNDALL_DENSITY_MASK = -0x100
    const val MIN_TYNDALL_DENSITY = 0.00001
    const val MAX_TYNDALL_DENSITY = 0.100
    const val DEFAULT_TYNDALL_DENSITY = 0.015
    const val DEFAULT_WATER_TYNDALL_DENSITY = 0.080
    const val MIN_WATER_TYNDALL_DENSITY = 0.001
    const val MAX_WATER_TYNDALL_DENSITY = 1.000

    const val MIN_RAIN_MINUTES = 1
    const val MAX_RAIN_SOAK_MINUTES = 30
    const val MAX_RAIN_DRY_MINUTES = 60
    const val DEFAULT_RAIN_SOAK_MINUTES = 5
    const val DEFAULT_RAIN_DRY_MINUTES = 10

    const val MIN_SUBSURFACE_MEAN_FREE_PATH = 0.01
    const val MAX_SUBSURFACE_MEAN_FREE_PATH = 0.50
    const val DEFAULT_SUBSURFACE_MEAN_FREE_PATH = 0.10

    const val MIN_EXPOSURE_COMPENSATION = -4.0
    const val MAX_EXPOSURE_COMPENSATION = 4.0
    const val DEFAULT_EXPOSURE_COMPENSATION = 0.0

    const val MIN_ADAPTATION_SPEED_BRIGHT = 0.05
    const val MAX_ADAPTATION_SPEED_BRIGHT = 2.0
    const val DEFAULT_ADAPTATION_SPEED_BRIGHT = 0.2

    const val MIN_ADAPTATION_SPEED_DARK = 0.2
    const val MAX_ADAPTATION_SPEED_DARK = 5.0
    const val DEFAULT_ADAPTATION_SPEED_DARK = 1.5

    var enabled = true
    var floatingTextMode = FloatingTextMode.RASTERIZED
    var selfMode = SelfMode.LIGHTING_ONLY
    var autoExposure = true
    var tonemapOperator: TonemapOperator = TonemapOperator.ACES
    var exposureCompensation = DEFAULT_EXPOSURE_COMPENSATION
        set(value) { field = if (value.isFinite()) value.coerceIn(MIN_EXPOSURE_COMPENSATION, MAX_EXPOSURE_COMPENSATION) else DEFAULT_EXPOSURE_COMPENSATION }
    var adaptationSpeedBright = DEFAULT_ADAPTATION_SPEED_BRIGHT
        set(value) { field = if (value.isFinite()) value.coerceIn(MIN_ADAPTATION_SPEED_BRIGHT, MAX_ADAPTATION_SPEED_BRIGHT) else DEFAULT_ADAPTATION_SPEED_BRIGHT }
    var adaptationSpeedDark = DEFAULT_ADAPTATION_SPEED_DARK
        set(value) { field = if (value.isFinite()) value.coerceIn(MIN_ADAPTATION_SPEED_DARK, MAX_ADAPTATION_SPEED_DARK) else DEFAULT_ADAPTATION_SPEED_DARK }
    var minEv = -8.0
    var maxEv = 14.0
    var centerWeight = 0.6
    var sunAzimuthOffsetDegrees = 0.0
    var sunIntensityMultiplier = 1.0
        set(value) { field = value.coerceIn(MIN_SUN_INTENSITY, MAX_SUN_INTENSITY) }
    var sunDiskSizeDegrees = 2.0
        set(value) { field = value.coerceIn(MIN_SUN_DISK_SIZE_DEGREES, MAX_SUN_DISK_SIZE_DEGREES) }
    var blockLightIntensityMultiplier = 1.0
        set(value) { field = value.coerceAtMost(MAX_BLOCK_LIGHT_INTENSITY) }
    var transparentIor = DEFAULT_TRANSPARENT_IOR
        set(value) {
            field = if (value.isFinite()) value.coerceIn(MIN_TRANSPARENT_IOR, MAX_TRANSPARENT_IOR) else DEFAULT_TRANSPARENT_IOR
        }
    var takerMaxBounces = 4
        set(value) { field = value.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES) }
    var diffuseMaxBounces = 2
        set(value) { field = value.coerceIn(0, MAX_TAKER_MAX_BOUNCES) }
    var neeAt = true
    var referenceMode = false
        set(value) {
            field = value
            if (Lumina.mcDlssLoaded) DLSSIntegration.updateReferenceMode()
        }
    var referenceSamples = 1024
        set(value) { field = value.coerceIn(1, 4_194_304) }
    var neeAtCandidates = 5
        set(value) { field = value.coerceIn(1, MAX_NEE_AT_CANDIDATES) }
    var neeAtLocalShare = 65
        set(value) { field = value.coerceIn(0, 100) }
    var neeAtGlobalFeedback = 75
        set(value) { field = value.coerceIn(0, MAX_NEE_AT_GLOBAL_FEEDBACK) }
    var neeAtHistoryDropoff = 0.005
        set(value) { field = if (value.isFinite()) value.coerceIn(0.0, 0.1) else 0.005 }
    var neeMaxBounce = 1
        set(value) { field = value.coerceIn(0, MAX_NEE_BOUNCE) }
    var takerSamplesPerPixel = DEFAULT_TAKER_SAMPLES
        set(value) { field = value.coerceIn(MIN_TAKER_SAMPLES, MAX_TAKER_SAMPLES) }
    var russianRoulette = true
    var reflectionGuides = ReflectionGuideMode.STABLE
    var mipBias = true
    var sharc = false
    var wetSurfaces = true
    var subsurface = false
    var subsurfaceMeanFreePath = DEFAULT_SUBSURFACE_MEAN_FREE_PATH
        set(value) {
            field = if (value.isFinite()) value.coerceIn(MIN_SUBSURFACE_MEAN_FREE_PATH, MAX_SUBSURFACE_MEAN_FREE_PATH) else DEFAULT_SUBSURFACE_MEAN_FREE_PATH
        }
    var rainSoakMinutes = DEFAULT_RAIN_SOAK_MINUTES
        set(value) { field = value.coerceIn(MIN_RAIN_MINUTES, MAX_RAIN_SOAK_MINUTES) }
    var rainDryMinutes = DEFAULT_RAIN_DRY_MINUTES
        set(value) { field = value.coerceIn(MIN_RAIN_MINUTES, MAX_RAIN_DRY_MINUTES) }
    var tyndallEffect = true
    var tyndallLightLines = true
    var tyndallDensity = DEFAULT_TYNDALL_DENSITY
        set(value) { field = if (value.isFinite()) value.coerceIn(MIN_TYNDALL_DENSITY, MAX_TYNDALL_DENSITY) else DEFAULT_TYNDALL_DENSITY }
    var waterTyndallDensity = DEFAULT_WATER_TYNDALL_DENSITY
        set(value) { field = if (value.isFinite()) value.coerceIn(MIN_WATER_TYNDALL_DENSITY, MAX_WATER_TYNDALL_DENSITY) else DEFAULT_WATER_TYNDALL_DENSITY }


    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            val json = JsonParser.parseString(Files.readString(path)).asJsonObject
            json.get("enabled")?.asBoolean?.let { enabled = it }
            floatingTextMode = json.floatingTextMode
            selfMode = json.selfMode
            json.get("sunAzimuthOffsetDegrees")?.asDouble?.let {
                sunAzimuthOffsetDegrees = it.coerceIn(MIN_SUN_AZIMUTH_DEGREES, MAX_SUN_AZIMUTH_DEGREES)
            }
            json.get("sunIntensityMultiplier")?.asDouble?.let { sunIntensityMultiplier = it }
            json.get("sunDiskSizeDegrees")?.asDouble?.let { sunDiskSizeDegrees = it }
            json.get("blockLightIntensityMultiplier")?.asDouble?.let { blockLightIntensityMultiplier = it }
            json.get("transparentIor")?.asDouble?.let { transparentIor = it }

            val legacyTaker = json.get("ambientMaxBounces")?.asInt
            val legacySamples = json.get("takerSamplesPerPixel")?.asInt
            val legacyRetries = json.get("takerMaxRetries")?.asInt
            (legacySamples ?: legacyRetries)?.let {
                takerSamplesPerPixel = it.coerceIn(MIN_TAKER_SAMPLES, MAX_TAKER_SAMPLES)
            }
            json.get("takerMaxBounces")?.asInt?.let {
                takerMaxBounces = it.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES)
            } ?: legacyTaker?.let {
                takerMaxBounces = it.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES)
            }
            json.get("diffuseMaxBounces")?.asInt?.let { diffuseMaxBounces = it }
            json.get("neeAt")?.asBoolean?.let { neeAt = it }
            json.get("referenceMode")?.asBoolean?.let { referenceMode = it }
            json.get("referenceSamples")?.asInt?.let { referenceSamples = it }
            json.get("neeAtCandidates")?.asInt?.let { neeAtCandidates = it }
            json.get("neeAtLocalShare")?.asInt?.let { neeAtLocalShare = it }
            json.get("neeAtGlobalFeedback")?.asInt?.let { neeAtGlobalFeedback = it }
            json.get("neeAtHistoryDropoff")?.asDouble?.let { neeAtHistoryDropoff = it }
            (json.get("neeMaxBounce") ?: json.get("sunNeeMaxBounce"))?.asInt?.let { neeMaxBounce = it }
            json.get("russianRoulette")?.asBoolean?.let { russianRoulette = it }
            json.get("reflectionGuides")?.asString?.let { reflectionGuides = ReflectionGuideMode.byId(it) }
            json.get("mipBias")?.asBoolean?.let { mipBias = it }
            json.get("sharc")?.asBoolean?.let { sharc = it }
            json.get("wetSurfaces")?.asBoolean?.let { wetSurfaces = it }
            json.get("subsurface")?.asBoolean?.let { subsurface = it }
            json.get("subsurfaceMeanFreePath")?.asDouble?.let { subsurfaceMeanFreePath = it }
            json.get("rainSoakMinutes")?.asInt?.let { rainSoakMinutes = it }
            json.get("rainDryMinutes")?.asInt?.let { rainDryMinutes = it }
            json.get("tyndallEffect")?.asBoolean?.let { tyndallEffect = it }
            json.get("hazeDensity")?.asDouble?.let { tyndallDensity = it }
            json.get("waterTyndallDensity")?.asDouble?.let { waterTyndallDensity = it }
            json.get("autoExposure")?.asBoolean?.let { autoExposure = it }
            json.get("tonemapOperator")?.asString?.let { tonemapOperator = TonemapOperator.byId(it) }
            json.get("exposureCompensation")?.asDouble?.let { exposureCompensation = it }
            json.get("adaptationSpeedBright")?.asDouble?.let { adaptationSpeedBright = it }
            json.get("adaptationSpeedDark")?.asDouble?.let { adaptationSpeedDark = it }
            json.get("minEv")?.asDouble?.let { minEv = it }
            json.get("maxEv")?.asDouble?.let { maxEv = it }
            json.get("centerWeight")?.asDouble?.let { centerWeight = it }
        }
        HardwareRaySupport.refreshEnabled()
    }

    fun saveConfig() {
        val json = JsonObject().apply {
            addProperty("enabled", enabled)
            this.floatingTextMode = LuminaConfig.floatingTextMode
            this.selfMode = LuminaConfig.selfMode
            addProperty("autoExposure", autoExposure)
            addProperty("tonemapOperator", tonemapOperator.id)
            addProperty("exposureCompensation", exposureCompensation)
            addProperty("adaptationSpeedBright", adaptationSpeedBright)
            addProperty("adaptationSpeedDark", adaptationSpeedDark)
            addProperty("minEv", minEv)
            addProperty("maxEv", maxEv)
            addProperty("centerWeight", centerWeight)
            addProperty("sunAzimuthOffsetDegrees", sunAzimuthOffsetDegrees.coerceIn(MIN_SUN_AZIMUTH_DEGREES, MAX_SUN_AZIMUTH_DEGREES))
            addProperty("sunIntensityMultiplier", sunIntensityMultiplier)
            addProperty("sunDiskSizeDegrees", sunDiskSizeDegrees)
            addProperty("blockLightIntensityMultiplier", blockLightIntensityMultiplier)
            addProperty("transparentIor", transparentIor)
            addProperty("takerMaxBounces", takerMaxBounces.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES))
            addProperty("takerSamplesPerPixel", takerSamplesPerPixel.coerceIn(MIN_TAKER_SAMPLES, MAX_TAKER_SAMPLES))
            addProperty("diffuseMaxBounces", diffuseMaxBounces)
            addProperty("neeAt", neeAt)
            addProperty("referenceMode", referenceMode)
            addProperty("referenceSamples", referenceSamples)
            addProperty("neeAtCandidates", neeAtCandidates)
            addProperty("neeAtLocalShare", neeAtLocalShare)
            addProperty("neeAtGlobalFeedback", neeAtGlobalFeedback)
            addProperty("neeAtHistoryDropoff", neeAtHistoryDropoff)
            addProperty("neeMaxBounce", neeMaxBounce)
            addProperty("russianRoulette", russianRoulette)
            addProperty("reflectionGuides", reflectionGuides.id)
            addProperty("mipBias", mipBias)
            addProperty("sharc", sharc)
            addProperty("wetSurfaces", wetSurfaces)
            addProperty("subsurface", subsurface)
            addProperty("subsurfaceMeanFreePath", subsurfaceMeanFreePath)
            addProperty("rainSoakMinutes", rainSoakMinutes)
            addProperty("rainDryMinutes", rainDryMinutes)
            addProperty("tyndallEffect", tyndallEffect)
            addProperty("hazeDensity", tyndallDensity)
            addProperty("waterTyndallDensity", waterTyndallDensity)
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}

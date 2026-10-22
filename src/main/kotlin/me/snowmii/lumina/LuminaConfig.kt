package me.snowmii.lumina

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Files

object LuminaConfig {
    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")

    const val MIN_SUN_AZIMUTH_DEGREES = -180.0
    const val MAX_SUN_AZIMUTH_DEGREES = 180.0
    const val MIN_SUN_INTENSITY = 0.0
    const val MAX_SUN_INTENSITY = 20.0
    const val MIN_SUN_DISK_SIZE_DEGREES = 0.1
    const val MAX_SUN_DISK_SIZE_DEGREES = 10.0
    const val MIN_TAKER_MAX_BOUNCES = 0
    const val MAX_TAKER_MAX_BOUNCES = 16
    const val MIN_TAKER_SAMPLES = 1
    const val MAX_TAKER_SAMPLES = 16
    const val DEFAULT_TAKER_SAMPLES = 1
    const val MIN_ACCEL_SECTION_RADIUS = 1
    const val MAX_ACCEL_SECTION_RADIUS = 32
    const val MAX_PBR_DEPTH_MULTIPLIER = 10.0
    const val DEFAULT_TRANSPARENT_IOR = 1.5
    const val MIN_TRANSPARENT_IOR = 1.0
    const val MAX_TRANSPARENT_IOR = 3.0
    // Preserve the high 24 float bits; the low byte carries the existing render flags.
    const val TYNDALL_DENSITY_MASK = -0x100
    const val MIN_TYNDALL_DENSITY = 0.0001
    const val MAX_TYNDALL_DENSITY = 0.100
    const val DEFAULT_TYNDALL_DENSITY = 0.004
    const val DEFAULT_WATER_TYNDALL_DENSITY = 0.080
    const val MIN_WATER_TYNDALL_DENSITY = 0.001
    const val MAX_WATER_TYNDALL_DENSITY = 1.000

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
    var dynamicGeometryTracing = true
    var autoExposure = true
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
    var sunDiskSizeDegrees = 2.0
    var blockLightIntensityMultiplier = 1.0
    var reliefEnabled = true
    var pbrDepthMultiplier = 1.0
        set(value) {
            field = if (value.isFinite()) value.coerceIn(0.0, MAX_PBR_DEPTH_MULTIPLIER) else 1.0
        }
    val effectivePbrDepthMultiplier: Float
        get() = if (reliefEnabled) pbrDepthMultiplier.toFloat() else 0f
    var transparentIor = DEFAULT_TRANSPARENT_IOR
        set(value) {
            field = if (value.isFinite()) value.coerceIn(MIN_TRANSPARENT_IOR, MAX_TRANSPARENT_IOR) else DEFAULT_TRANSPARENT_IOR
        }
    /** Maximum continuation rays from the visible surface; zero keeps primary emission and direct NEE. */
    var takerMaxBounces = 4
        set(value) { field = value.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES) }
    /** Maximum diffuse continuation events within the total budget. */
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
    var neeAtCandidates = 5 // Shipped RTXPT default; each candidate has no visibility ray.
        set(value) { field = value.coerceIn(1, 32) }
    var neeAtLocalShare = 65
        set(value) { field = value.coerceIn(0, 100) }
    var neeAtGlobalFeedback = 75
        set(value) { field = value.coerceIn(0, 95) }
    var neeAtHistoryDropoff = 0.005
        set(value) { field = if (value.isFinite()) value.coerceIn(0.0, 0.1) else 0.005 }
    /** Last path vertex that runs NEE (0 = primary only); deeper vertices rely on BSDF hits. */
    var neeAtMaxVertex = 1
        set(value) { field = value.coerceIn(0, MAX_TAKER_MAX_BOUNCES) }
    var russianRouletteStart = 3
        set(value) { field = value.coerceIn(1, MAX_TAKER_MAX_BOUNCES) }
    var takerSamplesPerPixel = DEFAULT_TAKER_SAMPLES
        set(value) { field = value.coerceIn(MIN_TAKER_SAMPLES, MAX_TAKER_SAMPLES) }
    var russianRoulette = true
    var mipBias = true
    var fireflyFilter = 0            // RTXPT-style firefly cap, x metered scene luminance (0 = off; biased)
    var tyndallEffect = true
    var tyndallDensity = DEFAULT_TYNDALL_DENSITY
        set(value) { field = if (value.isFinite()) value.coerceIn(MIN_TYNDALL_DENSITY, MAX_TYNDALL_DENSITY) else DEFAULT_TYNDALL_DENSITY }
    var waterTyndallDensity = DEFAULT_WATER_TYNDALL_DENSITY
        set(value) { field = if (value.isFinite()) value.coerceIn(MIN_WATER_TYNDALL_DENSITY, MAX_WATER_TYNDALL_DENSITY) else DEFAULT_WATER_TYNDALL_DENSITY }

    /** HW BLAS/TLAS radius in sections (Chebyshev, XYZ). */
    var hwAccelSectionRadius = 4
    val accelSectionRadius: Int get() = hwAccelSectionRadius.coerceIn(MIN_ACCEL_SECTION_RADIUS, MAX_ACCEL_SECTION_RADIUS)
    val accelBlockRadius: Int get() = accelSectionRadius * 16

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            val json = JsonParser.parseString(Files.readString(path)).asJsonObject
            json.get("enabled")?.asBoolean?.let { enabled = it }
            json.get("dynamicGeometryTracing")?.asBoolean?.let { dynamicGeometryTracing = it }
            json.get("sunAzimuthOffsetDegrees")?.asDouble?.let {
                sunAzimuthOffsetDegrees = it.coerceIn(MIN_SUN_AZIMUTH_DEGREES, MAX_SUN_AZIMUTH_DEGREES)
            }
            json.get("sunIntensityMultiplier")?.asDouble?.let {
                sunIntensityMultiplier = it.coerceIn(MIN_SUN_INTENSITY, MAX_SUN_INTENSITY)
            }
            json.get("sunDiskSizeDegrees")?.asDouble?.let {
                sunDiskSizeDegrees = it.coerceIn(MIN_SUN_DISK_SIZE_DEGREES, MAX_SUN_DISK_SIZE_DEGREES)
            }
            json.get("blockLightIntensityMultiplier")?.asDouble?.let { blockLightIntensityMultiplier = it }
            json.get("pbrDepthMultiplier")?.asDouble?.let { pbrDepthMultiplier = it }
            json.get("reliefEnabled")?.asBoolean?.let { reliefEnabled = it }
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
            json.get("russianRouletteStart")?.asInt?.let { russianRouletteStart = it }
            json.get("neeAtMaxVertex")?.asInt?.let { neeAtMaxVertex = it }
            json.get("russianRoulette")?.asBoolean?.let { russianRoulette = it }
            json.get("mipBias")?.asBoolean?.let { mipBias = it }
            json.get("fireflyFilter")?.asInt?.let { fireflyFilter = it.coerceIn(0, 10000) }
            json.get("hwAccelSectionRadius")?.asInt?.let {
                hwAccelSectionRadius = it.coerceIn(MIN_ACCEL_SECTION_RADIUS, MAX_ACCEL_SECTION_RADIUS)
            }
            json.get("tyndallEffect")?.asBoolean?.let { tyndallEffect = it }
            // World-anchored height fog: the old camera-proximity "tyndallDensity" would read as thick fog.
            json.get("tyndallBaseDensity")?.asDouble?.let { tyndallDensity = it }
            json.get("waterTyndallDensity")?.asDouble?.let { waterTyndallDensity = it }
            json.get("autoExposure")?.asBoolean?.let { autoExposure = it }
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
            addProperty("dynamicGeometryTracing", dynamicGeometryTracing)
            addProperty("autoExposure", autoExposure)
            addProperty("exposureCompensation", exposureCompensation)
            addProperty("adaptationSpeedBright", adaptationSpeedBright)
            addProperty("adaptationSpeedDark", adaptationSpeedDark)
            addProperty("minEv", minEv)
            addProperty("maxEv", maxEv)
            addProperty("centerWeight", centerWeight)
            addProperty("sunAzimuthOffsetDegrees", sunAzimuthOffsetDegrees.coerceIn(MIN_SUN_AZIMUTH_DEGREES, MAX_SUN_AZIMUTH_DEGREES))
            addProperty("sunIntensityMultiplier", sunIntensityMultiplier.coerceIn(MIN_SUN_INTENSITY, MAX_SUN_INTENSITY))
            addProperty("sunDiskSizeDegrees", sunDiskSizeDegrees.coerceIn(MIN_SUN_DISK_SIZE_DEGREES, MAX_SUN_DISK_SIZE_DEGREES))
            addProperty("blockLightIntensityMultiplier", blockLightIntensityMultiplier)
            addProperty("pbrDepthMultiplier", pbrDepthMultiplier)
            addProperty("reliefEnabled", reliefEnabled)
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
            addProperty("russianRouletteStart", russianRouletteStart)
            addProperty("neeAtMaxVertex", neeAtMaxVertex)
            addProperty("russianRoulette", russianRoulette)
            addProperty("mipBias", mipBias)
            addProperty("fireflyFilter", fireflyFilter)
            addProperty("tyndallEffect", tyndallEffect)
            addProperty("tyndallBaseDensity", tyndallDensity)
            addProperty("waterTyndallDensity", waterTyndallDensity)
            addProperty("hwAccelSectionRadius", hwAccelSectionRadius.coerceIn(MIN_ACCEL_SECTION_RADIUS, MAX_ACCEL_SECTION_RADIUS))
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}

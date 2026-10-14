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
    const val MIN_TAKER_MAX_BOUNCES = 1
    const val MAX_TAKER_MAX_BOUNCES = 8
    const val MIN_TAKER_SAMPLES = 1
    const val MAX_TAKER_SAMPLES = 16
    const val DEFAULT_TAKER_SAMPLES = 1
    const val MIN_ACCEL_SECTION_RADIUS = 1
    const val MAX_ACCEL_SECTION_RADIUS = 32
    const val MAX_PBR_DEPTH_MULTIPLIER = 10.0
    const val DEFAULT_TRANSPARENT_IOR = 1.5
    const val MIN_TRANSPARENT_IOR = 1.0
    const val MAX_TRANSPARENT_IOR = 3.0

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
    /** Rays from the visible surface. 1 = that ray only, same as legacy ambientMaxBounces. */
    var takerMaxBounces = 2
    var takerSamplesPerPixel = DEFAULT_TAKER_SAMPLES
        set(value) { field = value.coerceIn(MIN_TAKER_SAMPLES, MAX_TAKER_SAMPLES) }
    var takerMaxRetries: Int
        get() = takerSamplesPerPixel
        set(value) { takerSamplesPerPixel = value }
    var checkerboardGi = false
    var halfResolutionBounces = false
    var russianRoulette = true
    var mipBias = true
    /** Learned block-light NEE (screen tiles at primary hits, block-face lists after); off = BSDF-only emitters. */
    var learnedLightSampling = false
    /** Propose emissive box directions and evaluate actual ray-hit emission; requires learned lights. */
    var surfaceNee = false
    /** Surface proposals at vertices < N (primary = 0); 0 keeps them at every learned vertex. */
    var surfaceNeeDepth = 0
        set(value) { field = value.coerceIn(0, 15) }
    /** Unshadowed RIS candidates per learned-light NEE ray (1 preserves the original sampler). */
    var neeCandidates = 1
    /** With learned lights: later vertices trace one ray, light NEE (path ends) or the BSDF continuation. */
    var oneRayBounces = false
    /** Learned-light knobs (options screen); every setting stays unbiased, they trade noise and cost. */
    var learnedListShare = 80        // % of picks from the learned list, rest from the global pick
    var learnedSunShare = 50         // % of the global pick that goes to the sun while it is up
    var learnedLightDepth = 0        // learned NEE on the first n bounces (0 = all); deeper bounces sun-only
    var learnedCellLists = true      // block-face lists at bounces (off: global pick only)
    var oneRayContinue = 50          // one-ray mode: % chance a bounce continues instead of sampling a light
    var neeFirstContinuation = false // after NEE, continue with chance indirect / (indirect + direct)
    var sharedLightPick = 0          // pixels per 2^n x 2^n tile share the light pick (0 = off)
    var fireflyFilter = 0            // RTXPT-style firefly cap, x metered scene luminance (0 = off; biased)
    var worldPrimaryLists = true     // primary hits use screen-tile-sized lists kept in world space (else screen tiles)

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
            json.get("checkerboardGi")?.asBoolean?.let { checkerboardGi = it }
            json.get("halfResolutionBounces")?.asBoolean?.let { halfResolutionBounces = it }
            json.get("russianRoulette")?.asBoolean?.let { russianRoulette = it }
            json.get("mipBias")?.asBoolean?.let { mipBias = it }
            json.get("learnedLightSampling")?.asBoolean?.let { learnedLightSampling = it }
            json.get("surfaceNee")?.asBoolean?.let { surfaceNee = it }
            json.get("surfaceNeeDepth")?.asInt?.let { surfaceNeeDepth = it }
            json.get("neeCandidates")?.asInt?.let { neeCandidates = it.coerceIn(1, 8) }
            json.get("oneRayBounces")?.asBoolean?.let { oneRayBounces = it }
            json.get("learnedListShare")?.asInt?.let { learnedListShare = it.coerceIn(0, 100) }
            json.get("learnedSunShare")?.asInt?.let { learnedSunShare = it.coerceIn(0, 100) }
            json.get("learnedLightDepth")?.asInt?.let { learnedLightDepth = it.coerceIn(0, 8) }
            json.get("learnedCellLists")?.asBoolean?.let { learnedCellLists = it }
            json.get("oneRayContinue")?.asInt?.let { oneRayContinue = it.coerceIn(5, 95) }
            json.get("neeFirstContinuation")?.asBoolean?.let { neeFirstContinuation = it }
            json.get("sharedLightPick")?.asInt?.let { sharedLightPick = it.coerceIn(0, 3) }
            json.get("worldPrimaryLists")?.asBoolean?.let { worldPrimaryLists = it }
            json.get("fireflyFilter")?.asInt?.let { fireflyFilter = it.coerceIn(0, 10000) }
            json.get("hwAccelSectionRadius")?.asInt?.let {
                hwAccelSectionRadius = it.coerceIn(MIN_ACCEL_SECTION_RADIUS, MAX_ACCEL_SECTION_RADIUS)
            }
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
            addProperty("checkerboardGi", checkerboardGi)
            addProperty("halfResolutionBounces", halfResolutionBounces)
            addProperty("russianRoulette", russianRoulette)
            addProperty("mipBias", mipBias)
            addProperty("learnedLightSampling", learnedLightSampling)
            addProperty("surfaceNee", surfaceNee)
            addProperty("surfaceNeeDepth", surfaceNeeDepth)
            addProperty("neeCandidates", neeCandidates)
            addProperty("oneRayBounces", oneRayBounces)
            addProperty("learnedListShare", learnedListShare)
            addProperty("learnedSunShare", learnedSunShare)
            addProperty("learnedLightDepth", learnedLightDepth)
            addProperty("learnedCellLists", learnedCellLists)
            addProperty("oneRayContinue", oneRayContinue)
            addProperty("neeFirstContinuation", neeFirstContinuation)
            addProperty("sharedLightPick", sharedLightPick)
            addProperty("worldPrimaryLists", worldPrimaryLists)
            addProperty("fireflyFilter", fireflyFilter)
            addProperty("hwAccelSectionRadius", hwAccelSectionRadius.coerceIn(MIN_ACCEL_SECTION_RADIUS, MAX_ACCEL_SECTION_RADIUS))
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}

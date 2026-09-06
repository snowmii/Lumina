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
    const val MIN_GIVER_MAX_BOUNCES = 1
    const val MAX_GIVER_MAX_BOUNCES = 8
    const val MIN_SUN_SKYLIGHT_THRESHOLD = 0
    const val MAX_SUN_SKYLIGHT_THRESHOLD = 15
    const val MIN_ACCEL_SECTION_RADIUS = 1
    const val MAX_ACCEL_SECTION_RADIUS = 16

    var enabled = true
    var sunAzimuthOffsetDegrees = 0.0
    var sunIntensityMultiplier = 1.0
    var sunDiskSizeDegrees = 2.0
    var blockLightIntensityMultiplier = 1.0
    /** Screen-side path depth. Migrated from legacy ambientMaxBounces. */
    var takerMaxBounces = 2
    var giverEnabled = true
    var giverMaxBounces = 4
    var hollowGlass = false
    /** Vanilla skylight threshold (0-15) for casting sun visibility rays and sunlight giver rays. */
    var sunSkylightThreshold = 0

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

            val legacyTaker = json.get("ambientMaxBounces")?.asInt
            json.get("takerMaxBounces")?.asInt?.let {
                takerMaxBounces = it.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES)
            } ?: legacyTaker?.let {
                takerMaxBounces = it.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES)
            }
            json.get("giverEnabled")?.asBoolean?.let { giverEnabled = it }
            json.get("giverMaxBounces")?.asInt?.let {
                giverMaxBounces = it.coerceIn(MIN_GIVER_MAX_BOUNCES, MAX_GIVER_MAX_BOUNCES)
            }
            json.get("hollowGlass")?.asBoolean?.let { hollowGlass = it }
            json.get("sunSkylightThreshold")?.asInt?.let {
                sunSkylightThreshold = it.coerceIn(MIN_SUN_SKYLIGHT_THRESHOLD, MAX_SUN_SKYLIGHT_THRESHOLD)
            }
            json.get("hwAccelSectionRadius")?.asInt?.let {
                hwAccelSectionRadius = it.coerceIn(MIN_ACCEL_SECTION_RADIUS, MAX_ACCEL_SECTION_RADIUS)
            }
        }
        HardwareRaySupport.refreshEnabled()
    }

    fun saveConfig() {
        val json = JsonObject().apply {
            addProperty("enabled", enabled)
            addProperty("sunAzimuthOffsetDegrees", sunAzimuthOffsetDegrees.coerceIn(MIN_SUN_AZIMUTH_DEGREES, MAX_SUN_AZIMUTH_DEGREES))
            addProperty("sunIntensityMultiplier", sunIntensityMultiplier.coerceIn(MIN_SUN_INTENSITY, MAX_SUN_INTENSITY))
            addProperty("sunDiskSizeDegrees", sunDiskSizeDegrees.coerceIn(MIN_SUN_DISK_SIZE_DEGREES, MAX_SUN_DISK_SIZE_DEGREES))
            addProperty("blockLightIntensityMultiplier", blockLightIntensityMultiplier)
            addProperty("takerMaxBounces", takerMaxBounces.coerceIn(MIN_TAKER_MAX_BOUNCES, MAX_TAKER_MAX_BOUNCES))
            addProperty("giverEnabled", giverEnabled)
            addProperty("giverMaxBounces", giverMaxBounces.coerceIn(MIN_GIVER_MAX_BOUNCES, MAX_GIVER_MAX_BOUNCES))
            addProperty("hollowGlass", hollowGlass)
            addProperty("sunSkylightThreshold", sunSkylightThreshold.coerceIn(MIN_SUN_SKYLIGHT_THRESHOLD, MAX_SUN_SKYLIGHT_THRESHOLD))
            addProperty("hwAccelSectionRadius", hwAccelSectionRadius.coerceIn(MIN_ACCEL_SECTION_RADIUS, MAX_ACCEL_SECTION_RADIUS))
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}

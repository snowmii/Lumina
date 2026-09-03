package me.snowmii.lumina

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.snowmii.lumina.engine.HardwareRaySupport
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Files

object LuminaConfig {
    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")

    var enabled = true
    var sunAzimuthOffsetDegrees = 0.0
    var sunIntensityMultiplier = 1.0
    var sunDiskSizeDegrees = 2.0
    var blockLightIntensityMultiplier = 1.0
    /** Screen-side path depth. Migrated from legacy ambientMaxBounces. */
    var takerMaxBounces = 2
    var giverEnabled = true
    var giverMaxBounces = 4
    var giverSourcesPerFrame = 128
    var hollowGlass = false
    /** Vanilla skylight threshold (0-15) for casting sun visibility rays and sunlight giver rays. */
    var sunSkylightThreshold = 0

    /** HW BLAS/TLAS radius in sections (Chebyshev, XYZ). */
    var hwAccelSectionRadius = 4
    val accelSectionRadius: Int get() = hwAccelSectionRadius.coerceIn(1, 16)
    val accelBlockRadius: Int get() = accelSectionRadius * 16

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            val json = JsonParser.parseString(Files.readString(path)).asJsonObject
            json.get("enabled")?.asBoolean?.let { enabled = it }
            json.get("sunAzimuthOffsetDegrees")?.asDouble?.let { sunAzimuthOffsetDegrees = it.coerceIn(-180.0, 180.0) }
            json.get("sunIntensityMultiplier")?.asDouble?.let { sunIntensityMultiplier = it.coerceIn(0.0, 20.0) }
            json.get("sunDiskSizeDegrees")?.asDouble?.let { sunDiskSizeDegrees = it.coerceIn(0.1, 10.0) }
            json.get("blockLightIntensityMultiplier")?.asDouble?.let { blockLightIntensityMultiplier = it }

            val legacyTaker = json.get("ambientMaxBounces")?.asInt
            json.get("takerMaxBounces")?.asInt?.let { takerMaxBounces = it.coerceIn(1, 8) }
                ?: legacyTaker?.let { takerMaxBounces = it.coerceIn(1, 8) }
            json.get("giverEnabled")?.asBoolean?.let { giverEnabled = it }
            json.get("giverMaxBounces")?.asInt?.let { giverMaxBounces = it.coerceIn(1, 8) }
            json.get("giverSourcesPerFrame")?.asInt?.let { giverSourcesPerFrame = it.coerceIn(1, 4096) }
            json.get("hollowGlass")?.asBoolean?.let { hollowGlass = it }
            json.get("sunSkylightThreshold")?.asInt?.let { sunSkylightThreshold = it.coerceIn(0, 15) }
            json.get("hwAccelSectionRadius")?.asInt?.let { hwAccelSectionRadius = it.coerceIn(1, 16) }
        }
        HardwareRaySupport.refreshEnabled()
    }

    fun saveConfig() {
        val json = JsonObject().apply {
            addProperty("enabled", enabled)
            addProperty("sunAzimuthOffsetDegrees", sunAzimuthOffsetDegrees.coerceIn(-180.0, 180.0))
            addProperty("sunIntensityMultiplier", sunIntensityMultiplier.coerceIn(0.0, 20.0))
            addProperty("sunDiskSizeDegrees", sunDiskSizeDegrees.coerceIn(0.1, 10.0))
            addProperty("blockLightIntensityMultiplier", blockLightIntensityMultiplier)
            addProperty("takerMaxBounces", takerMaxBounces.coerceIn(1, 8))
            addProperty("giverEnabled", giverEnabled)
            addProperty("giverMaxBounces", giverMaxBounces.coerceIn(1, 8))
            addProperty("giverSourcesPerFrame", giverSourcesPerFrame.coerceIn(1, 4096))
            addProperty("hollowGlass", hollowGlass)
            addProperty("sunSkylightThreshold", sunSkylightThreshold.coerceIn(0, 15))
            addProperty("hwAccelSectionRadius", hwAccelSectionRadius.coerceIn(1, 16))
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}

package me.snowmii.lumina

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.snowmii.lumina.engine.HardwareRaySupport
import me.snowmii.lumina.engine.RayPassMode
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Files

object LuminaConfig {

    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")

    var enabled = true
    var sunAzimuthOffsetDegrees = 0.0
    var sunIntensityMultiplier = 1.0
    var blockLightIntensityMultiplier = 1.0
    var sunRayMode = RayPassMode.HARDWARE
    var emissiveRayMode = RayPassMode.HARDWARE
    var ambientRayMode = RayPassMode.HARDWARE
    /** Opaque bounces allowed while searching for emissive or sky (1 = no bounce). */
    var ambientMaxBounces = 2
    /** Sun path depth: 1 = direct only; >1 BSDF-bounces only after an unblocked sun ray. */
    var sunMaxBounces = 1
    /**
     * HW BLAS/TLAS radius in sections (Chebyshev, XYZ).
     * Full render-distance coverage blows host/device memory; keep this small.
     */
    var hwAccelSectionRadius = 4

    val accelSectionRadius: Int get() = hwAccelSectionRadius.coerceIn(1, 16)

    /**
     * Accel radius in blocks, and therefore the ray budget for every HW pass:
     * past this the TLAS holds no geometry, so a longer ray can only report a
     * false miss.
     */
    val accelBlockRadius: Int get() = accelSectionRadius * 16
    /** Samples per pixel per frame for emissive + ambient (1–16). */
    var raysPerPixel = 1
    /** Extra tries when a sample misses (0 = no retries / single attempt, max 8) for emissive + ambient. */
    var lightReguess = 8

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            val json = JsonParser.parseString(Files.readString(path)).asJsonObject
            json.get("enabled")?.asBoolean?.let { enabled = it }
            json.get("sunAzimuthOffsetDegrees")?.asDouble?.let { sunAzimuthOffsetDegrees = it }
            json.get("sunIntensityMultiplier")?.asDouble?.let { sunIntensityMultiplier = it }
            json.get("blockLightIntensityMultiplier")?.asDouble?.let { blockLightIntensityMultiplier = it }
            json.get("raysPerPixel")?.asInt?.let { raysPerPixel = it.coerceIn(1, 16) }
            json.get("lightReguess")?.let { el ->
                when {
                    el.isJsonPrimitive && el.asJsonPrimitive.isNumber ->
                        lightReguess = el.asInt.coerceIn(0, 8)
                    el.isJsonPrimitive && el.asJsonPrimitive.isBoolean ->
                        lightReguess = if (el.asBoolean) 8 else 0
                }
            }
            json.get("ambientMaxBounces")?.asInt?.let { ambientMaxBounces = it.coerceIn(1, 8) }
            json.get("sunMaxBounces")?.asInt?.let { sunMaxBounces = it.coerceIn(1, 8) }
            json.get("hwAccelSectionRadius")?.asInt?.let { hwAccelSectionRadius = it.coerceIn(1, 16) }

            val legacyHw = json.get("hardwareRayTracing")?.asBoolean
            val fallback = when (legacyHw) {
                false -> RayPassMode.SOFTWARE
                else -> RayPassMode.HARDWARE
            }
            sunRayMode = RayPassMode.fromName(json.get("sunRayMode")?.asString, fallback)
            emissiveRayMode = RayPassMode.fromName(json.get("emissiveRayMode")?.asString, fallback)
            ambientRayMode = RayPassMode.fromName(json.get("ambientRayMode")?.asString, fallback)
            // Ambient is hardware-only; migrate legacy software config.
            if (ambientRayMode == RayPassMode.SOFTWARE) ambientRayMode = RayPassMode.HARDWARE
        }
        HardwareRaySupport.refreshEnabled()
    }

    fun saveConfig() {
        val json = JsonObject().apply {
            addProperty("enabled", enabled)
            addProperty("sunAzimuthOffsetDegrees", sunAzimuthOffsetDegrees)
            addProperty("sunIntensityMultiplier", sunIntensityMultiplier)
            addProperty("blockLightIntensityMultiplier", blockLightIntensityMultiplier)
            addProperty("sunRayMode", sunRayMode.name)
            addProperty("emissiveRayMode", emissiveRayMode.name)
            addProperty("ambientRayMode", ambientRayMode.name)
            addProperty("ambientMaxBounces", ambientMaxBounces)
            addProperty("sunMaxBounces", sunMaxBounces)
            addProperty("hwAccelSectionRadius", hwAccelSectionRadius)
            addProperty("raysPerPixel", raysPerPixel)
            addProperty("lightReguess", lightReguess)
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}
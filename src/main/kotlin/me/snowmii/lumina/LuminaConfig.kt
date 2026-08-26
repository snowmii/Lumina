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

    var sunAzimuthOffsetDegrees = 0.0
    var sunIntensityMultiplier = 1.0
    var blockLightIntensityMultiplier = 1.0
    var sunRayMode = RayPassMode.HARDWARE
    var emissiveRayMode = RayPassMode.HARDWARE
    var ambientRayMode = RayPassMode.HARDWARE
    /** Max blocks an ambient scatter ray may travel before giving up. */
    var ambientMaxBlocks = 64
    /**
     * HW BLAS/TLAS radius in sections (Chebyshev, XYZ).
     * Full render-distance coverage blows host/device memory; keep this small.
     */
    var hwAccelSectionRadius = 4
    /** Samples per pixel per frame for emissive + ambient (1–16). */
    var raysPerPixel = 1
    /** Extra tries when a sample misses (0 = no retries / single attempt, max 8) for emissive + ambient. */
    var lightReguess = 8
    /** Visible frames before a radiance-cache entry expires; off-screen entries freeze. */
    var radianceCacheMaxAgeFrames = 120

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            val json = JsonParser.parseString(Files.readString(path)).asJsonObject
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
            json.get("ambientMaxBlocks")?.asInt?.let { ambientMaxBlocks = it.coerceIn(1, 256) }
            json.get("hwAccelSectionRadius")?.asInt?.let { hwAccelSectionRadius = it.coerceIn(1, 16) }
            json.get("radianceCacheMaxAgeFrames")?.asInt?.let {
                radianceCacheMaxAgeFrames = it.coerceIn(2, 600)
            }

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
            addProperty("sunAzimuthOffsetDegrees", sunAzimuthOffsetDegrees)
            addProperty("sunIntensityMultiplier", sunIntensityMultiplier)
            addProperty("blockLightIntensityMultiplier", blockLightIntensityMultiplier)
            addProperty("sunRayMode", sunRayMode.name)
            addProperty("emissiveRayMode", emissiveRayMode.name)
            addProperty("ambientRayMode", ambientRayMode.name)
            addProperty("ambientMaxBlocks", ambientMaxBlocks)
            addProperty("hwAccelSectionRadius", hwAccelSectionRadius)
            addProperty("raysPerPixel", raysPerPixel)
            addProperty("lightReguess", lightReguess)
            addProperty("radianceCacheMaxAgeFrames", radianceCacheMaxAgeFrames)
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}
/** human blessed **/
package me.snowmii.lumina.setting

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.TonemapOperator
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.nio.file.Files

object LuminaConfig : Settings() {
    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")

    init {
        section("general")
    }

    var enabled by setting(true) {
        if (Lumina.dlssLoaded) DLSSIntegration.updateReferenceMode()
        TerrainAccel.retry()
        Lumina.luminaRenderer.tracedLastFrame = false
    }
    var floatingTextMode by setting(FloatingTextMode.RASTERIZED, ::resetHistory)
    var selfMode by setting(SelfMode.LIGHTING_ONLY, ::resetHistory)
    var referenceMode by setting(false) {
        if (Lumina.dlssLoaded) DLSSIntegration.updateReferenceMode()
        HardwarePathTracer.resetReference()
    }
    var referenceSamples by setting(
        1024,
        128..65_536,
        " spp",
        powersOfTwo = true,
        onChange = HardwarePathTracer::resetReference,
    )

    init {
        section("image")
    }

    var autoExposure by setting(true)
    var exposureCompensation by setting(0.0, -4.0..4.0, " EV")
    var tonemapOperator: TonemapOperator by setting(TonemapOperator.ACES) {
        if (Lumina.dlssLoaded) DLSSIntegration.updateTonemapOperator(tonemapOperator.ordinal)
        resetHistory()
    }

    init {
        section("light")
    }

    var sunAzimuthOffsetDegrees by setting(0.0, -180.0..180.0, "°")
    var sunIntensityMultiplier by setting(1.0, 0.0..4.0, "×")
    var sunDiskSizeDegrees by setting(2.0, 0.1..4.0, "°")
    var blockLightIntensityMultiplier by setting(1.0, 0.1..4.0, "×")

    init {
        section("path")
    }

    var takerMaxBounces by setting(4, 0..16)
    var diffuseMaxBounces by setting(3, 0..16)
    var takerSamplesPerPixel by setting(1, 1..16, onChange = ::resetHistory)
    var russianRoulette by setting(true, ::resetHistory)
    var sharc by setting(true, ::resetHistory)
    var reflectionGuides by setting(ReflectionGuideMode.FRESNEL, ::resetHistory)
    var mipBias by setting(true, ::resetHistory)

    init {
        section("lights")
    }

    var neeAt by setting(true, ::resetHistory)
    var neeAtCandidates by setting(5, 1..32)
    var neeMaxBounce by setting(3, 0..3)

    init {
        section("surfaces")
    }

    var transparentIor by setting(1.5, 1.0..3.0, onChange = ::resetHistory)
    var wetSurfaces by setting(true, ::resetHistory)
    var rainSoakMinutes by setting(5, 1..30, " min")
    var rainDryMinutes by setting(10, 1..60, " min")
    var subsurface by setting(false, ::resetHistory)
    var subsurfaceMeanFreePath by setting(0.10, 0.01..0.50, " m", ::resetHistory)

    private fun resetHistory() = Lumina.luminaRenderer.requestHistoryReset()

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching { read(JsonParser.parseString(Files.readString(path)).asJsonObject) }
            .onFailure { LoggerFactory.getLogger("lumina-config").warn("Could not load {}", path, it) }
    }

    fun saveConfig() {
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(write()))
    }
}

val Enum<*>.id: String get() = name.lowercase()

inline fun <reified E : Enum<E>> enumById(id: String): E = enumValues<E>().first { it.id.equals(id, ignoreCase = true) }

enum class FloatingTextMode {
    RASTERIZED, RAYTRACED
}

enum class SelfMode {
    HIDDEN, LIGHTING_ONLY, FULL
}

/** How glass and water reflections are traced and guided for DLSS-RR; see docs/stable-reflection-guides.md. */
enum class ReflectionGuideMode {
    ALWAYS, FRESNEL
}

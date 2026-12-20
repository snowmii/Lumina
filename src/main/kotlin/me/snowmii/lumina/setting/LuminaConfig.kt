package me.snowmii.lumina.setting

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.accel.features.FeatureShapes
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.material.Emission
import me.snowmii.lumina.engine.material.EmissiveSprites
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.display.HdrDisplay
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.nio.file.Files

object LuminaConfig : Settings() {
    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")

    init {
        section("general")
    }

    var enabled by setting(true) {
        if (Lumina.dlssLoaded) {
            DLSSIntegration.updateReferenceMode()
            DLSSIntegration.syncFrameGeneration()
        }
        TerrainAccel.retry()
        Lumina.luminaRenderer.tracedLastFrame = false
    }
    var floatingTextMode by setting(FloatingTextMode.RASTERIZED, onChange = ::resetHistory)
    var selfMode by setting(SelfMode.LIGHTING_ONLY, onChange = ::resetHistory)
    var referenceMode by setting(false) {
        if (Lumina.dlssLoaded) DLSSIntegration.updateReferenceMode()
        HardwarePathTracer.resetReference()
    }
    var referenceSamples by setting(
        1024,
        128..65_536,
        " spp",
        powersOfTwo = true,
        visible = { referenceMode },
        onChange = HardwarePathTracer::resetReference,
    )

    init {
        section("image")
    }

    var autoExposure by setting(true)
    var exposureCompensation by setting(0.0, -4.0..4.0, " EV")
    var tonemapOperator: TonemapOperator by setting(TonemapOperator.ACES)
    var bloom by setting(0.04, 0.0..0.2)
    var hdrEnabled by setting(true, visible = { HdrDisplay.supported }) {
        syncHdrDisplay()
        HdrDisplay.onSettingChanged()
    }
    var hdrManualCalibration by setting(false, visible = { HdrDisplay.active }, onChange = ::syncHdrDisplay)
    var hdrPaperWhiteNits by setting(200, 80..480, " nits", visible = { HdrDisplay.active && hdrManualCalibration }, onChange = ::syncHdrDisplay)
    var hdrPeakNits by setting(1000, 200..4000, " nits", visible = { HdrDisplay.active && hdrManualCalibration }, onChange = ::syncHdrDisplay)

    init {
        syncHdrDisplay()
    }

    init {
        section("light")
    }

    var sunAzimuthOffsetDegrees by setting(0.0, -180.0..180.0, "°")
    var sunIntensityMultiplier by setting(1.0, 0.0..4.0, "×")
    var blockLightIntensityMultiplier by setting(1.0, 0.1..4.0, "×")
    var emitterAreaScaling by setting(Emission.DEFAULT_AREA_SCALING.toDouble(), 0.0..1.0) {
        EmissiveSprites.refreshRadiances()
        FeatureShapes.clear()
        Lumina.luminaRenderer.invalidateGeometryEpoch()
    }

    init {
        section("path")
    }

    var maxBounces by setting(4, 0..16)
    var diffuseMaxBounces by setting(3, 0..16)
    var samplesPerPixel by setting(1, 1..16, onChange = ::resetHistory)
    var russianRoulette by setting(true, onChange = ::resetHistory)
    var irradianceCache by setting(true, onChange = ::resetHistory)
    var cacheTolerance by setting(0.10, 0.02..0.50, visible = { irradianceCache })
    var reflectionGuides by setting(ReflectionGuideMode.FRESNEL, onChange = ::resetHistory)
    var mipBias by setting(true, onChange = ::resetHistory)

    init {
        section("lights")
    }

    var neeAt by setting(true, onChange = ::resetHistory)
    var neeMaxBounce by setting(1, 0..3, visible = { neeAt })
    var cellTrainingInterval by setting(8, 1..64, powersOfTwo = true, visible = { neeAt }, onChange = ::resetHistory)
    var globalDiscoveryFloor by setting(0.10, 0.02..0.50, visible = { neeAt })

    init {
        section("surfaces")
    }

    var transparentIor by setting(1.5, 1.0..3.0, onChange = ::resetHistory)
    var waterNormal by setting(WaterNormalMode.NOISE, onChange = ::resetHistory)
    var wetSurfaces by setting(true, onChange = ::resetHistory)
    var rainSoakMinutes by setting(5, 1..30, " min", visible = { wetSurfaces })
    var rainDryMinutes by setting(10, 1..60, " min", visible = { wetSurfaces })
    var subsurface by setting(SubsurfaceMode.THIN_SHEET, onChange = ::resetHistory)
    var reliefMode by setting(ReliefMode.AUTO) {
        Lumina.luminaRenderer.invalidateGeometryEpoch()
    }
    var reliefScale by setting(1.0, 0.25..2.0, "x", { reliefMode != ReliefMode.OFF }, ::resetHistory)

    init {
        section("debug")
    }

    var vramOverlay by setting(false)
    var timingOverlay by setting(false)
    var debugView by setting(DebugView.OFF)

    private fun syncHdrDisplay() {
        HdrDisplay.configure(
            enabled = hdrEnabled,
            manualCalibration = hdrManualCalibration,
            paperWhiteNits = hdrPaperWhiteNits.toFloat(),
            peakNits = hdrPeakNits.toFloat(),
        )
    }

    private fun resetHistory() = Lumina.luminaRenderer.requestHistoryReset()

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            read(JsonParser.parseString(Files.readString(path)).asJsonObject)
            syncHdrDisplay()
        }.onFailure { LoggerFactory.getLogger("lumina-config").warn("Could not load {}", path, it) }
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

/** Where water surface ripples come from: the resource pack's water texture, or generated waves. */
enum class WaterNormalMode {
    PACK, NOISE
}

/** Whether light passes through thin sheets such as leaves and plants. */
enum class SubsurfaceMode {
    OFF, THIN_SHEET
}

enum class SelfMode {
    HIDDEN, LIGHTING_ONLY, FULL
}

/** How glass and water reflections are traced and guided for DLSS-RR. */
enum class ReflectionGuideMode {
    ALWAYS, FRESNEL
}

enum class DebugView(val replacesShading: Boolean) {
    OFF(false), SHADING_NORMAL(true), GEOMETRIC_NORMAL(true), ALBEDO(true), ROUGHNESS(true), WORLD_GRID(false),
    IRRADIANCE_CACHE(false),
}

enum class ReliefMode {
    OFF, AUTO, SHARP, SMOOTH
}

enum class TonemapOperator {
    ACES, REINHARD, REINHARD_MODIFIED, HABLE_UC2, HEJI_HABLE_ALU, KHRONOS_NEUTRAL, AGX, LINEAR
}

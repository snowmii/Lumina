package me.snowmii.lumina.setting

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

object LuminaConfig : Settings() {
    enum class Change {
        ENABLED,
        REFERENCE_MODE,
        REFERENCE_SAMPLES,
        HISTORY_RESET,
        HDR_ENABLED,
        HDR_CALIBRATION,
        EMITTER_AREA_SCALING,
        RELIEF_MODE,
        LOADED,
    }

    const val DEFAULT_EMITTER_AREA_SCALING = 0.65

    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")
    private val listeners = CopyOnWriteArrayList<(Change) -> Unit>()

    var hdrSupported: () -> Boolean = { false }
    var hdrActive: () -> Boolean = { false }

    fun addChangeListener(listener: (Change) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeChangeListener(listener: (Change) -> Unit) {
        listeners.remove(listener)
    }

    private fun emit(change: Change) {
        for (listener in listeners) listener(change)
    }

    private fun resetHistory() {
        emit(Change.HISTORY_RESET)
    }

    init {
        section("general")
    }

    var enabled by setting(true) {
        emit(Change.ENABLED)
    }
    var floatingTextMode by setting(FloatingTextMode.RASTERIZED, onChange = ::resetHistory)
    var selfMode by setting(SelfMode.LIGHTING_ONLY, onChange = ::resetHistory)
    var referenceMode by setting(false) {
        emit(Change.REFERENCE_MODE)
    }
    var referenceSamples by setting(
        1024,
        128..65_536,
        " spp",
        powersOfTwo = true,
        visible = { referenceMode },
    ) {
        emit(Change.REFERENCE_SAMPLES)
    }

    init {
        section("image")
    }

    var autoExposure by setting(true)
    var exposureCompensation by setting(0.0, -4.0..4.0, " EV")
    var tonemapOperator: TonemapOperator by setting(TonemapOperator.ACES)
    var bloom by setting(0.04, 0.0..0.2)
    var hdrEnabled by setting(true, visible = { hdrSupported() }) {
        emit(Change.HDR_ENABLED)
    }
    var hdrManualCalibration by setting(false, visible = { hdrActive() }) {
        emit(Change.HDR_CALIBRATION)
    }
    var hdrPaperWhiteNits by setting(200, 80..480, " nits", visible = { hdrActive() && hdrManualCalibration }) {
        emit(Change.HDR_CALIBRATION)
    }
    var hdrPeakNits by setting(1000, 200..4000, " nits", visible = { hdrActive() && hdrManualCalibration }) {
        emit(Change.HDR_CALIBRATION)
    }

    init {
        section("light")
    }

    var sunAzimuthOffsetDegrees by setting(0.0, -180.0..180.0, "°")
    var sunIntensityMultiplier by setting(1.0, 0.0..4.0, "×")
    var blockLightIntensityMultiplier by setting(1.0, 0.1..4.0, "×")
    var emitterAreaScaling by setting(DEFAULT_EMITTER_AREA_SCALING, 0.0..1.0) {
        emit(Change.EMITTER_AREA_SCALING)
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
        emit(Change.RELIEF_MODE)
    }
    var reliefScale by setting(1.0, 0.25..2.0, "x", { reliefMode != ReliefMode.OFF }, ::resetHistory)

    init {
        section("debug")
    }

    var vramOverlay by setting(false)
    var timingOverlay by setting(false)
    var debugView by setting(DebugView.OFF)

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            read(JsonParser.parseString(Files.readString(path)).asJsonObject)
            emit(Change.LOADED)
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

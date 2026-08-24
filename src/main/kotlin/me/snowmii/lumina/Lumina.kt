package me.snowmii.lumina

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mojang.blaze3d.platform.InputConstants
import me.snowmii.dlss.api.BeforeDlssEvaluation
import me.snowmii.dlss.api.RayReconstruction
import me.snowmii.dlss.api.rayReconstructionGuidesOf
import me.snowmii.dlss.client.ClientRuntime
import net.minecraft.client.Minecraft
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.loader.api.FabricLoader
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.minecraft.client.KeyMapping
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import java.nio.file.Files

@Suppress("MagicNumber")
object Lumina : ClientModInitializer {
    const val MOD_ID = "lumina"

    @JvmField
    val mcDlssLoaded: Boolean = FabricLoader.getInstance().isModLoaded("mc-dlss")

    @JvmField
    val BLAS_TLAS_DEBUG: Identifier = id("blas_tlas")

    @JvmField
    val AMBIENT_MATERIAL_DEBUG: Identifier = id("ambient_materials")

    @JvmField
    val AMBIENT_NORMAL_DEBUG: Identifier = id("ambient_normals")

    @JvmField
    var luminaRenderer: LuminaRenderer = LuminaRenderer()

    @Volatile
    private var worldRendered = false

    /** Resets at the start of each {@code renderLevel} call. */
    @JvmStatic
    fun resetWorldRender() {
        worldRendered = false
    }

    /**
     * Runs Lumina lighting once per world frame. mc-dlss invokes this from
     * {@code BeforeDlssEvaluation}; {@link me.snowmii.lumina.mixin.GameRendererMixin} covers
     * the DLSS-off fallback after {@code LevelRenderer.render}.
     */
    @JvmStatic
    fun renderWorldIfNeeded() {
        if (worldRendered || Minecraft.getInstance().level == null) return
        worldRendered = true
        luminaRenderer.render()
    }

    /** Latest RR guide pack; see docs/rr-guides.md. Null until first frame / after resize. */
    @JvmField
    @Volatile
    var guides: LuminaGuideFrame? = null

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
    /** Lumina emissive temporal accum. When on, DLSS (jitter/RR) is forced off. */
    var temporalAccumulation = false
    /** Samples per pixel per frame for emissive + ambient (1–16). */
    var raysPerPixel = 1
    /** Extra tries when a sample misses (0 = no retries / single attempt, max 8) for emissive + ambient. */
    var lightReguess = 8

    private val configFile get() = FabricLoader.getInstance().configDir.resolve("lumina.json")

    override fun onInitializeClient() {
        LuminaVkBootstrap.install()
        loadConfig()
        HardwareRaySupport.refreshEnabled()
        me.snowmii.lumina.mixin.DebugScreenEntriesInvoker.luminaRegister(id("hw_rt"), LuminaDebugEntry)
        me.snowmii.lumina.mixin.DebugScreenEntriesInvoker.luminaRegister(BLAS_TLAS_DEBUG, LuminaAccelDebugEntry)
        me.snowmii.lumina.mixin.DebugScreenEntriesInvoker.luminaRegister(
            AMBIENT_MATERIAL_DEBUG,
            LuminaMaterialDebugEntry,
        )
        me.snowmii.lumina.mixin.DebugScreenEntriesInvoker.luminaRegister(
            AMBIENT_NORMAL_DEBUG,
            LuminaMaterialDebugEntry,
        )

        BeforeDlssEvaluation.EVENT.register { renderWorldIfNeeded() }

        if (mcDlssLoaded) {
            // mc-dlss owns the RR toggle; Lumina only supplies guides when asked.
            RayReconstruction.guides = {
                // Accum owns denoising; do not hand guides to RR while it is on.
                if (temporalAccumulation) null
                else guides?.let {
                    rayReconstructionGuidesOf(
                        it.noisyColor,
                        it.diffuseAlbedo,
                        it.specularAlbedo,
                        it.normalRoughness,
                        it.specularHitDistance,
                    )
                }
            }
        }

        val optionsKey = KeyMappingHelper.registerKeyMapping(
            KeyMapping(
                "key.lumina.options", InputConstants.Type.KEYBOARD,
                InputConstants.KEY_SEMICOLON, KeyMapping.Category.MISC
            )
        )
        ClientTickEvents.END_CLIENT_TICK.register { client ->
            if (optionsKey.consumeClick()) client.gui.setScreen(LuminaOptionsScreen(PauseScreen(true)))
        }
        ScreenEvents.AFTER_INIT.register { client, screen, width, _ ->
            if (screen is PauseScreen && screen.showsPauseMenu()) {
                Screens.getWidgets(screen) += Button.builder(Component.translatable("options.lumina.title")) {
                    client.gui.setScreen(LuminaOptionsScreen(screen))
                }.bounds(width - 104, 4, 100, 20).build()
            }
        }
    }

    fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

    fun wantsHardwareRays(): Boolean =
        sunRayMode == RayPassMode.HARDWARE ||
            emissiveRayMode == RayPassMode.HARDWARE ||
            ambientRayMode == RayPassMode.HARDWARE

    /** Forces DLSS off so projection jitter / RR cannot fight Lumina history. */
    fun disableDlssForAccumulation() {
        if (!mcDlssLoaded || !temporalAccumulation) return
        val controls = ClientRuntime.active().activeControls()
        if (controls != null) {
            if (controls.rayReconstructionEnabled) controls.setRayReconstructionEnabled(false)
            if (controls.enabled) controls.setEnabled(false)
        } else {
            RayReconstruction.enabled = false
        }
    }

    fun loadConfig() {
        val path = configFile
        if (!Files.exists(path)) return
        runCatching {
            val json = JsonParser.parseString(Files.readString(path)).asJsonObject
            json.get("sunAzimuthOffsetDegrees")?.asDouble?.let { sunAzimuthOffsetDegrees = it }
            json.get("sunIntensityMultiplier")?.asDouble?.let { sunIntensityMultiplier = it }
            json.get("blockLightIntensityMultiplier")?.asDouble?.let { blockLightIntensityMultiplier = it }
            json.get("temporalAccumulation")?.asBoolean?.let { temporalAccumulation = it }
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
            addProperty("temporalAccumulation", temporalAccumulation)
            addProperty("raysPerPixel", raysPerPixel)
            addProperty("lightReguess", lightReguess)
        }
        Files.writeString(configFile, GsonBuilder().setPrettyPrinting().create().toJson(json))
    }
}

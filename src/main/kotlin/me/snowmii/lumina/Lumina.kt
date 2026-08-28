package me.snowmii.lumina

import me.snowmii.lumina.engine.*

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mojang.blaze3d.platform.InputConstants
import me.snowmii.lumina.mixin.DebugScreenEntriesInvoker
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
    val AMBIENT_NORMAL_DEBUG: Identifier = id("ambient_normals")

    @JvmField
    val CURRENT_BLAS_WIREFRAME_DEBUG: Identifier = id("current_blas_wireframe")

    @JvmField
    val CURRENT_BLAS_DEPTH_DEBUG: Identifier = id("current_blas_depth")

    @JvmField
    var luminaRenderer: LuminaRenderer = LuminaRenderer()

    /** Latest RR guide pack; see docs/rr-guides.md. Null until first frame / after resize. */
    @JvmField
    @Volatile
    var guides: LuminaGuideFrame? = null


    override fun onInitializeClient() {
        LuminaVkBootstrap.install()
        LuminaConfig.loadConfig()
        HardwareRaySupport.refreshEnabled()
        DebugScreenEntriesInvoker.luminaRegister(id("hw_rt"), LuminaDebugEntry)
        DebugScreenEntriesInvoker.luminaRegister(BLAS_TLAS_DEBUG, LuminaAccelDebugEntry)
        DebugScreenEntriesInvoker.luminaRegister(
            AMBIENT_NORMAL_DEBUG,
            LuminaMaterialDebugEntry,
        )
        DebugScreenEntriesInvoker.luminaRegister(
            CURRENT_BLAS_WIREFRAME_DEBUG,
            LuminaMaterialDebugEntry,
        )
        DebugScreenEntriesInvoker.luminaRegister(
            CURRENT_BLAS_DEPTH_DEBUG,
            LuminaMaterialDebugEntry,
        )

        if (mcDlssLoaded) McDlssIntegration.install()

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
        LuminaConfig.enabled && (LuminaConfig.sunRayMode == RayPassMode.HARDWARE ||
                LuminaConfig.emissiveRayMode == RayPassMode.HARDWARE ||
                LuminaConfig.ambientRayMode == RayPassMode.HARDWARE)

    /**
     * Whether the software DDA scene is needed at all. HARDWARE passes never fall back to
     * software, so nothing captures or uploads [me.snowmii.lumina.engine.RayScene] unless a
     * pass is explicitly SOFTWARE. Ambient has no software path.
     */
    fun wantsSoftwareRays(): Boolean =
        LuminaConfig.enabled && (LuminaConfig.sunRayMode == RayPassMode.SOFTWARE ||
                LuminaConfig.emissiveRayMode == RayPassMode.SOFTWARE)


    @Volatile
    private var worldRendered = false


    /** Resets at the start of each {@code renderLevel} call. */
    @JvmStatic
    fun resetWorldRender() {
        worldRendered = false
        guides = null
        luminaRenderer.beginWorldFrame()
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
        if (LuminaConfig.enabled) luminaRenderer.render()
    }
}

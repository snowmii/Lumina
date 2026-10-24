package me.snowmii.lumina

import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.gi.HardwareGiverTakerGi
import me.snowmii.lumina.mixin.DebugScreenEntriesInvoker
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.debug.DebugEntryCategory
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer
import net.minecraft.client.gui.components.debug.DebugScreenEntry
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.LevelChunk

@Suppress("MagicNumber")
object Lumina : ClientModInitializer {
    const val MOD_ID = "lumina"

    @JvmField
    val mcDlssLoaded: Boolean = FabricLoader.getInstance().isModLoaded("mc-dlss")

    @JvmField
    val sodiumLoaded: Boolean = FabricLoader.getInstance().isModLoaded("sodium")

    @JvmField
    val BLAS_TLAS_DEBUG: Identifier = id("blas_tlas")

    @JvmField
    val BLAS_TRIANGLES_DEBUG: Identifier = id("blas_triangles")

    @JvmField
    var luminaRenderer: LuminaRenderer = LuminaRenderer()

    /** Latest RR guide pack; see docs/rr-guides.md. Null until first frame / after resize. */
    @JvmField
    @Volatile
    var guides: GuideFrame? = null


    override fun onInitializeClient() {
        LuminaVkBootstrap.install()
        LuminaConfig.loadConfig()
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(ReferenceWorld::stopping)
        HardwareRaySupport.refreshEnabled()
        HardwareRayAcceleration.install()
        HardwareGiverTakerGi.install()
        LuminaFrameProfiler.install()
        MemoryLog.install()
        DebugScreenEntriesInvoker.luminaRegister(id("hw_rt"), LuminaDebugEntry)
        DebugScreenEntriesInvoker.luminaRegister(BLAS_TLAS_DEBUG, LuminaAccelDebugEntry)
        DebugScreenEntriesInvoker.luminaRegister(BLAS_TRIANGLES_DEBUG, LuminaBlasTrianglesDebugEntry)
        if (mcDlssLoaded) DLSSIntegration.install()

        ScreenEvents.AFTER_INIT.register { client, screen, width, _ ->
            if (screen is PauseScreen && screen.showsPauseMenu()) {
                Screens.getWidgets(screen) += Button.builder(Component.translatable("options.lumina.title")) {
                    client.gui.setScreen(LuminaOptionsScreen(screen))
                }.bounds(width - 104, 4, 100, 20).build()
            }
        }
    }

    fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

    /** Hardware giver/taker GI is Lumina's only final lighting path. */
    @JvmStatic
    fun wantsHardwareRays(): Boolean = LuminaConfig.enabled


    @Volatile
    private var worldRendered = false


    /** Resets at the start of each {@code renderLevel} call. */
    @JvmStatic
    fun resetWorldRender() {
        ReferenceWorld.update()
        worldRendered = false
        guides = null
        me.snowmii.lumina.engine.geometry.DynamicGeometryCapture.clearFrame()
        luminaRenderer.beginWorldFrame()
    }

    @JvmStatic
    fun onLevelChange(newLevel: ClientLevel?) {
        if (newLevel == null) ReferenceWorld.release()
        if (newLevel == null) LuminaFrameProfiler.finishCaptureOnWorldExit()
        worldRendered = false
        guides = null
        luminaRenderer.onLevelChange(newLevel)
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

private object LuminaDebugEntry : DebugScreenEntry {
    override fun display(
        displayer: DebugScreenDisplayer,
        serverOrClientLevel: Level?,
        clientChunk: LevelChunk?,
        serverChunk: LevelChunk?,
    ) {
        displayer.addLine(HardwareRaySupport.debugLine())
        if (LuminaConfig.referenceMode) displayer.addLine(
            "Reference: ${HardwareGiverTakerGi.referenceSamples()} / ${LuminaConfig.referenceSamples} spp")
        LuminaFrameProfiler.debugLines().forEach(displayer::addLine)
    }
}

private object LuminaAccelDebugEntry : DebugScreenEntry {
    override fun display(
        displayer: DebugScreenDisplayer,
        serverOrClientLevel: Level?,
        clientChunk: LevelChunk?,
        serverChunk: LevelChunk?,
    ) = Unit

    override fun category(): DebugEntryCategory = DebugEntryCategory.RENDERER
}

private object LuminaBlasTrianglesDebugEntry : DebugScreenEntry {
    override fun display(
        displayer: DebugScreenDisplayer,
        serverOrClientLevel: Level?,
        clientChunk: LevelChunk?,
        serverChunk: LevelChunk?,
    ) = Unit

    override fun category(): DebugEntryCategory = DebugEntryCategory.RENDERER
}

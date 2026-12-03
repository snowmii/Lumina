package me.snowmii.lumina

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.debug.MemoryLog
import me.snowmii.lumina.debug.ReferenceWorld
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.mixin.accessor.DebugScreenEntriesInvoker
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.debug.DebugEntryCategory
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer
import net.minecraft.client.gui.components.debug.DebugScreenEntry
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.client.multiplayer.ClientLevel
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
    val BLAS_TLAS_DEBUG: Identifier = id("blas_tlas")

    @JvmStatic
    fun accelDebugVisible(): Boolean = Minecraft.getInstance().debugEntries.isCurrentlyEnabled(BLAS_TLAS_DEBUG)

    @Volatile
    private var worldRasterSkipped = false

    @JvmStatic
    fun latchFrameState() {
        worldRasterSkipped = HardwareRaySupport.available() &&
            HardwareRaySupport.lastGiverTakerHardware && TerrainAccel.worldAnchor() != null &&
            PbrMaterialAtlases.textureView != null && PbrMaterialAtlases.lookupView != null
    }

    @JvmStatic
    fun skipsWorldRaster(): Boolean = worldRasterSkipped

    @JvmField
    var luminaRenderer: LuminaRenderer = LuminaRenderer()

    @JvmField
    @Volatile
    var guides: Any? = null


    override fun onInitializeClient() {
        LuminaVkBootstrap.install()
        LuminaConfig.loadConfig()
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(ReferenceWorld::stopping)
        HardwareRaySupport.refreshEnabled()
        TerrainAccel.install()
        HardwarePathTracer.install()
        LuminaFrameProfiler.install()
        MemoryLog.install()
        DebugScreenEntriesInvoker.luminaRegister(id("hw_rt"), LuminaDebugEntry)
        DebugScreenEntriesInvoker.luminaRegister(BLAS_TLAS_DEBUG, LuminaAccelDebugEntry)
        if (mcDlssLoaded) DLSSIntegration.install()
        LuminaPanel.install()

        ScreenEvents.AFTER_INIT.register { client, screen, width, _ ->
            if (screen is PauseScreen && screen.showsPauseMenu()) {
                Screens.getWidgets(screen) += Button.builder(Component.translatable("options.lumina.title")) {
                    client.gui.setScreen(LuminaOptionsScreen(screen))
                }.bounds(width - 104, 4, 100, 20).build()
            }
        }
    }

    fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

    @JvmStatic
    fun wantsHardwareRays(): Boolean = LuminaConfig.enabled


    @Volatile
    private var worldRendered = false


    @JvmStatic
    fun resetWorldRender() {
        ReferenceWorld.update()
        worldRendered = false
        guides = null
        luminaRenderer.beginWorldFrame()
    }

    @JvmStatic
    fun onLevelChange(newLevel: ClientLevel?) {
        MemoryLog.mark(if (newLevel == null) "world.leave" else "world.enter")
        if (newLevel == null) ReferenceWorld.release()
        if (newLevel == null) LuminaFrameProfiler.finishCaptureOnWorldExit()
        worldRasterSkipped = false
        worldRendered = false
        guides = null
        HardwareRaySupport.lastGiverTakerHardware = false
        luminaRenderer.onLevelChange(newLevel)
        if (newLevel == null) MemoryLog.mark("world.leave.reclaimed")
    }

    @JvmStatic
    fun renderWorldIfNeeded() {
        if (worldRendered || Minecraft.getInstance().level == null) return
        worldRendered = true
        if (LuminaConfig.enabled) luminaRenderer.render()
    }

    @JvmStatic
    fun closeGpu() {
        runCatching { HardwarePathTracer.close() }
        runCatching { TerrainAccel.close() }
        runCatching { LuminaFrameProfiler.close() }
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
            "Reference: ${HardwarePathTracer.referenceSamples()} / ${LuminaConfig.referenceSamples} spp")
        LuminaFrameProfiler.debugLines().forEach(displayer::addLine)
    }
}

private object LuminaAccelDebugEntry : DebugScreenEntry {
    override fun display(
        displayer: DebugScreenDisplayer,
        serverOrClientLevel: Level?,
        clientChunk: LevelChunk?,
        serverChunk: LevelChunk?,
    ) {
        val snapshot = Lumina.luminaRenderer.accelDebugSnapshot() ?: return
        if (!snapshot.ready) {
            displayer.addLine("Accel Debug: waiting for TLAS")
            return
        }
        var built = 0
        var active = 0
        var proxies = 0
        var features = 0
        var featureTris = 0
        for (blas in snapshot.blases) {
            when {
                blas.feature -> {
                    features++
                    featureTris += blas.triangleCount
                }
                blas.proxy -> proxies++
                else -> {
                    built++
                    if (blas.rayActive) active++
                }
            }
        }
        displayer.addLine(
            "Accel Debug: TLAS ${snapshot.tlasInstanceCount} | Built $built (Active $active) | Proxy $proxies | Feature $features ($featureTris tris)"
        )
        displayer.addLine("Accel Legend: Cyan=Active  Slate=Inactive  Amber=Proxy  Green=Feature  Yellow=CamSec")
    }

    override fun category(): DebugEntryCategory = DebugEntryCategory.RENDERER
}

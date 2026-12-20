package me.snowmii.lumina

import me.snowmii.lumina.debug.overlay.DebugOverlay
import me.snowmii.lumina.debug.CaptureKey
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.debug.MemoryLog
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.exposure.LuminaExposure
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.frame.HdrDisplay
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.ConfigPanel
import me.snowmii.lumina.vk.VulkanContext
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import org.slf4j.LoggerFactory


object Lumina : ClientModInitializer {

    const val MOD_ID = "lumina"
    val mc get() = Minecraft.getInstance()

    @JvmField
    val dlssLoaded: Boolean = FabricLoader.getInstance().isModLoaded("mc-dlss")

    @Volatile
    private var worldRasterSkipped = false

    @JvmStatic
    fun latchFrameState() {
        worldRasterSkipped = LuminaConfig.enabled &&
            luminaRenderer.tracedLastFrame && TerrainAccel.worldAnchor() != null &&
            PbrMaterialAtlases.textureView != null && PbrMaterialAtlases.lookupView != null
    }

    @JvmStatic
    fun skipsWorldRaster(): Boolean = worldRasterSkipped

    @JvmField
    var luminaRenderer: LuminaRenderer = LuminaRenderer()


    override fun onInitializeClient() {
        LuminaConfig.loadConfig()
        TerrainAccel.install()
        HardwarePathTracer.install()
        LuminaFrameProfiler.install()
        MemoryLog.install()
        DebugOverlay.install()
        if (dlssLoaded) DLSSIntegration.install()
        ConfigPanel.install()
        CaptureKey.install()

        ScreenEvents.AFTER_INIT.register { client, screen, width, _ ->
            if (screen is PauseScreen && screen.showsPauseMenu()) {
                Screens.getWidgets(screen) += Button.builder(Component.translatable("options.lumina.title")) {
                    client.gui.setScreen(ConfigPanel())
                }.bounds(width - 104, 4, 100, 20).build()
            }
        }
    }

    fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

    @Volatile
    private var worldRendered = false


    @JvmStatic
    fun resetWorldRender() {
        worldRendered = false
        luminaRenderer.beginWorldFrame()
    }

    @JvmStatic
    fun onLevelChange(newLevel: ClientLevel?) {
        MemoryLog.mark(if (newLevel == null) "world.leave" else "world.enter")
        if (newLevel == null) LuminaFrameProfiler.finishCaptureOnWorldExit()
        if (newLevel != null && LuminaConfig.referenceMode) {
            LuminaConfig.referenceMode = false
            LuminaConfig.saveConfig()
        }
        worldRasterSkipped = false
        worldRendered = false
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
        for (close in listOf(HdrDisplay::closeGpu, HardwarePathTracer::close, TerrainAccel::close, LuminaExposure::close, LuminaFrameProfiler::close, { VulkanContext.getCurrent()?.closeAsyncCompute() })) {
            runCatching(close).onFailure { LoggerFactory.getLogger("lumina").warn("GPU teardown step failed", it) }
        }
    }
}

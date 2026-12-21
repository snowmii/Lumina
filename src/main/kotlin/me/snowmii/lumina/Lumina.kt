package me.snowmii.lumina

import me.snowmii.lumina.debug.CaptureKey
import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.debug.MemoryLog
import me.snowmii.lumina.debug.overlay.DebugOverlay
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.session.LuminaSession
import me.snowmii.lumina.setting.ConfigPanel
import me.snowmii.lumina.setting.LuminaConfig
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

object Lumina : ClientModInitializer {
    const val MOD_ID = "lumina"
    val mc get() = Minecraft.getInstance()

    @JvmField
    val dlssLoaded: Boolean = FabricLoader.getInstance().isModLoaded("mc-dlss")

    @JvmField
    var session: LuminaSession = LuminaSession()

    override fun onInitializeClient() {
        session.bindConfig()
        LuminaConfig.loadConfig()
        TerrainAccel.install()
        HardwarePathTracer.install()
        session.install()
        FrameInstrumentation.install()
        MemoryLog.install()
        DebugOverlay.install()
        if (dlssLoaded) DLSSIntegration.install()
        ConfigPanel.install(
            extraRows = { if (dlssLoaded) DLSSIntegration.panelRows() else emptyList() },
            onClosed = HardwarePathTracer::precompileForConfig,
            overlayMouse = DebugOverlay,
        )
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

    @JvmStatic
    fun latchFrameState() = session.latchFrameState()

    @JvmStatic
    fun skipsWorldRaster(): Boolean = session.skipsWorldRaster()

    @JvmStatic
    fun resetWorldRender() = session.beginWorldFrame()

    @JvmStatic
    fun onLevelChange(newLevel: ClientLevel?) {
        MemoryLog.mark(if (newLevel == null) "world.leave" else "world.enter")
        session.onLevelChange(newLevel)
        if (newLevel == null) MemoryLog.mark("world.leave.reclaimed")
    }

    @JvmStatic
    fun renderWorldIfNeeded() = session.renderWorldFrame()

    @JvmStatic
    fun closeGpu() = session.close()
}

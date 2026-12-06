package me.snowmii.lumina.debug.overlay

import com.google.gson.GsonBuilder
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.nio.file.Files

internal object OverlayLayout {
    class PanelState(var x: Int, var y: Int, var collapsed: Boolean = false)

    private class Saved(
        val panels: MutableMap<String, PanelState> = HashMap(),
        val folds: MutableMap<String, Boolean> = HashMap(),
    )

    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val file get() = FabricLoader.getInstance().configDir.resolve("lumina-overlay.json")
    private val saved: Saved by lazy(::load)

    fun panel(id: String, defaultX: Int, defaultY: Int): PanelState =
        saved.panels.getOrPut(id) { PanelState(defaultX, defaultY) }

    fun isExpanded(key: String, default: Boolean): Boolean = saved.folds[key] ?: default

    fun toggleFold(key: String, default: Boolean) {
        saved.folds[key] = !isExpanded(key, default)
        save()
    }

    fun toggleCollapsed(state: PanelState) {
        state.collapsed = !state.collapsed
        save()
    }

    fun save() {
        runCatching { Files.writeString(file, gson.toJson(saved)) }
            .onFailure { LoggerFactory.getLogger("lumina-overlay").warn("Could not save {}", file, it) }
    }

    private fun load(): Saved {
        if (!Files.exists(file)) return Saved()
        return runCatching { gson.fromJson(Files.readString(file), Saved::class.java) }
            .onFailure { LoggerFactory.getLogger("lumina-overlay").warn("Could not load {}", file, it) }
            .getOrNull() ?: Saved()
    }
}

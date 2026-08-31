package me.snowmii.lumina
import me.snowmii.lumina.engine.*

import net.minecraft.client.gui.components.debug.DebugScreenDisplayer
import net.minecraft.client.gui.components.debug.DebugScreenEntry
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.LevelChunk

/** F3 readout for final giver/taker hardware GI. */
object LuminaDebugEntry : DebugScreenEntry {
	override fun display(
		displayer: DebugScreenDisplayer,
		serverOrClientLevel: Level?,
		clientChunk: LevelChunk?,
		serverChunk: LevelChunk?,
	) {
		displayer.addLine(HardwareRaySupport.debugLine())
		LuminaFrameProfiler.debugLines().forEach(displayer::addLine)
	}
}

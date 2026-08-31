package me.snowmii.lumina

import net.minecraft.client.gui.components.debug.DebugScreenDisplayer
import net.minecraft.client.gui.components.debug.DebugScreenEntry
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.LevelChunk

/** F3 readout for sampled internal taker shader timings. */
object LuminaTakerProbeDebugEntry : DebugScreenEntry {
	override fun display(
		displayer: DebugScreenDisplayer,
		serverOrClientLevel: Level?,
		clientChunk: LevelChunk?,
		serverChunk: LevelChunk?,
	) {
		displayer.addLine("Lumina taker probe: sync readback disabled")
	}
}

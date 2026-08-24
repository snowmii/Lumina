package me.snowmii.lumina

import net.minecraft.client.gui.components.debug.DebugEntryCategory
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer
import net.minecraft.client.gui.components.debug.DebugScreenEntry
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.LevelChunk

/** F3+F6 debug renderer toggle for Lumina BLAS / TLAS bounds. */
object LuminaAccelDebugEntry : DebugScreenEntry {
	override fun display(
		displayer: DebugScreenDisplayer,
		serverOrClientLevel: Level?,
		clientChunk: LevelChunk?,
		serverChunk: LevelChunk?,
	) {
	}

	override fun category(): DebugEntryCategory = DebugEntryCategory.RENDERER
}

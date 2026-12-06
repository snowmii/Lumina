package me.snowmii.lumina.engine.accel

import net.minecraft.core.SectionPos.SECTION_SIZE
import kotlin.math.abs
import kotlin.math.floor

internal data class StationaryWorldAnchor(
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    val version: Long,
) {
    val blockX: Long get() = sectionX.toLong() * SECTION_SIZE
    val blockY: Long get() = sectionY.toLong() * SECTION_SIZE
    val blockZ: Long get() = sectionZ.toLong() * SECTION_SIZE

    fun select(cameraX: Double, cameraY: Double, cameraZ: Double, renderDistanceBlocks: Int): StationaryWorldAnchor {
        require(cameraX.isFinite() && cameraY.isFinite() && cameraZ.isFinite())
        require(renderDistanceBlocks > 0)
        if (abs(cameraX - blockX) <= renderDistanceBlocks &&
            abs(cameraY - blockY) <= renderDistanceBlocks &&
            abs(cameraZ - blockZ) <= renderDistanceBlocks
        ) return this
        return at(cameraX, cameraY, cameraZ, Math.incrementExact(version))
    }

    companion object {
        fun at(cameraX: Double, cameraY: Double, cameraZ: Double, version: Long = 1L): StationaryWorldAnchor {
            require(cameraX.isFinite() && cameraY.isFinite() && cameraZ.isFinite())
            require(version > 0L)
            return StationaryWorldAnchor(
                floor(cameraX / SECTION_SIZE).toInt(),
                floor(cameraY / SECTION_SIZE).toInt(),
                floor(cameraZ / SECTION_SIZE).toInt(),
                version,
            )
        }
    }
}

package me.snowmii.lumina.engine.accel.anchor

import kotlin.math.abs
import kotlin.math.floor

/** Immutable origin published together with the TLAS built in these coordinates. */
internal data class StationaryWorldAnchor(
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    val version: Long,
) {
    val blockX: Long get() = sectionX.toLong() * SECTION_SIZE
    val blockY: Long get() = sectionY.toLong() * SECTION_SIZE
    val blockZ: Long get() = sectionZ.toLong() * SECTION_SIZE

    /** Returns this same snapshot until travel exceeds the precision budget on any axis. */
    fun select(cameraX: Double, cameraY: Double, cameraZ: Double): StationaryWorldAnchor {
        require(cameraX.isFinite() && cameraY.isFinite() && cameraZ.isFinite())
        if (abs(cameraX - blockX) <= REANCHOR_DISTANCE &&
            abs(cameraY - blockY) <= REANCHOR_DISTANCE &&
            abs(cameraZ - blockZ) <= REANCHOR_DISTANCE) return this
        return at(cameraX, cameraY, cameraZ, Math.incrementExact(version))
    }

    companion object {
        private const val SECTION_SIZE = 16
        const val REANCHOR_DISTANCE = 2048.0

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

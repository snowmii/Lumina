package me.snowmii.lumina.engine.gi

import net.minecraft.core.SectionPos
import org.joml.Vector3d
import org.joml.Vector3f
import org.joml.Vector3fc

internal class CameraTranslationHistory {
    private var ready = false
    private val previousCamera = Vector3d()
    private val translation = Vector3f()

    fun invalidate() { ready = false }

    private fun worldCoordinate(section: Int, offset: Float): Double = section * SectionPos.SECTION_SIZE.toDouble() + offset

    fun delta(frame: PathTraceFrame): Vector3fc =
        if (!ready) translation.zero()
        else translation.set(
            (worldCoordinate(frame.currentSectionX, frame.cameraOffset.x) - previousCamera.x).toFloat(),
            (worldCoordinate(frame.currentSectionY, frame.cameraOffset.y) - previousCamera.y).toFloat(),
            (worldCoordinate(frame.currentSectionZ, frame.cameraOffset.z) - previousCamera.z).toFloat(),
        )

    fun submitted(frame: PathTraceFrame) {
        previousCamera.set(
            worldCoordinate(frame.currentSectionX, frame.cameraOffset.x),
            worldCoordinate(frame.currentSectionY, frame.cameraOffset.y),
            worldCoordinate(frame.currentSectionZ, frame.cameraOffset.z),
        )
        ready = true
    }
}

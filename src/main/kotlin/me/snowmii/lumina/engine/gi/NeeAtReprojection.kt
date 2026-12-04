package me.snowmii.lumina.engine.gi

import net.minecraft.core.SectionPos
import org.joml.Matrix4f
import org.joml.Vector3d
import org.joml.Vector3f
import org.joml.Vector3fc

internal class NeeAtReprojection {
    private var ready = false
    private val previousProjection = Matrix4f()
    private val previousWorldToView = Matrix4f()
    private val previousCamera = Vector3d()
    private val inverseProjection = Matrix4f()
    private val result = Matrix4f()
    private val translation = Vector3f()
    val cameraDelta: Vector3fc get() = translation

    fun invalidate() {
        ready = false
    }

    private fun worldCoordinate(section: Int, offset: Float): Double =
        section * SectionPos.SECTION_SIZE.toDouble() + offset

    fun matrix(frame: PathTraceFrame): Matrix4f {
        if (!ready) {
            translation.zero()
            return result.identity()
        }
        translation.set(
            (worldCoordinate(frame.currentSectionX, frame.cameraOffset.x) - previousCamera.x).toFloat(),
            (worldCoordinate(frame.currentSectionY, frame.cameraOffset.y) - previousCamera.y).toFloat(),
            (worldCoordinate(frame.currentSectionZ, frame.cameraOffset.z) - previousCamera.z).toFloat(),
        )
        return result.set(previousProjection).mul(previousWorldToView)
            .translate(translation)
            .mul(frame.viewToWorld)
            .mul(inverseProjection.set(frame.projection).invert())
    }

    fun submitted(frame: PathTraceFrame) {
        previousProjection.set(frame.projection)
        previousWorldToView.set(frame.viewToWorld).invert()
        previousCamera.set(
            worldCoordinate(frame.currentSectionX, frame.cameraOffset.x),
            worldCoordinate(frame.currentSectionY, frame.cameraOffset.y),
            worldCoordinate(frame.currentSectionZ, frame.cameraOffset.z),
        )
        ready = true
    }
}

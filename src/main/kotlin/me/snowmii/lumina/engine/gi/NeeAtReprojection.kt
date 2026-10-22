package me.snowmii.lumina.engine.gi

import org.joml.Matrix4f
import org.joml.Vector3d

/** Camera history for NEE-AT also works without DLSS; world positions stay in double precision. */
internal class NeeAtReprojection {
    private var ready = false
    private val previousProjection = Matrix4f()
    private val previousWorldToView = Matrix4f()
    private val previousCamera = Vector3d()
    private val inverseProjection = Matrix4f()
    private val result = Matrix4f()

    fun invalidate() { ready = false }

    fun matrix(frame: GiverTakerFrame): Matrix4f {
        frame.specularReprojection?.let { return it }
        if (!ready) return result.identity()
        return result.set(previousProjection).mul(previousWorldToView)
            .translate(
                (frame.currentSectionX * 16.0 + frame.cameraOffset.x - previousCamera.x).toFloat(),
                (frame.currentSectionY * 16.0 + frame.cameraOffset.y - previousCamera.y).toFloat(),
                (frame.currentSectionZ * 16.0 + frame.cameraOffset.z - previousCamera.z).toFloat(),
            )
            .mul(frame.viewToWorld).mul(inverseProjection.set(frame.projection).invert())
    }

    /** Only committed submissions advance history. Deferred or failed frames must not move it. */
    fun submitted(frame: GiverTakerFrame) {
        previousProjection.set(frame.projection)
        previousWorldToView.set(frame.viewToWorld).invert()
        previousCamera.set(frame.currentSectionX * 16.0 + frame.cameraOffset.x,
            frame.currentSectionY * 16.0 + frame.cameraOffset.y, frame.currentSectionZ * 16.0 + frame.cameraOffset.z)
        ready = true
    }
}

package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.accel.HardwareRayScene
import me.snowmii.lumina.SkylightFrame
import org.joml.Matrix4f
import org.joml.Vector3f

/** Existing raster targets and camera state consumed by fresh taker transport. */
data class GiverTakerFrame(
    val albedo: GpuTextureView,
    val normal: GpuTextureView,
    val position: GpuTextureView,
    val specularAlbedo: GpuTextureView,
    val primaryMaterial: GpuTextureView,
    val primaryOptical: GpuTextureView,
    val geometricNormal: GpuTextureView,
    val materialAtlas: GpuTextureView,
    val blockAtlas: GpuTextureView,
    val sceneColor: GpuTextureView,
    val sceneDepth: GpuTextureView,
    val output: GpuTextureView,
    val width: Int,
    val height: Int,
    val viewToWorld: Matrix4f,
    val projection: Matrix4f,
    val currentSectionX: Int,
    val currentSectionY: Int,
    val currentSectionZ: Int,
    val cameraOffset: Vector3f,
    val viewEyeOffset: Vector3f,
    val skyColor: Vector3f,
    val skylight: SkylightFrame,
    val frameIndex: Int,
    val takerMaxBounces: Int,
    val blockLightIntensity: Float = 1f,
    val accelMaxDistance: Float = 64f,
    val pbrDepthMultiplier: Float = 1f,
    val transparentIor: Float = 1.5f,
    val takerSamplesPerPixel: Int = 1,
    val checkerboardGi: Boolean = false,
    val halfResolutionBounces: Boolean = false,
    val russianRoulette: Boolean = true,
    val specularReprojection: Matrix4f? = null,
    val anchorVersion: Long = 0L,
    val rrHistoryReset: Boolean = false,
    /** Learned block-light NEE (screen tiles + world cells); null keeps BSDF-only emitters. */
    val learnedLightScene: HardwareRayScene? = null,
    val oneRayBounces: Boolean = false,
) {
    // Both modes reconstruct in resolve; half resolution already keeps every first query, so it wins.
    val useCheckerboard: Boolean get() = checkerboardGi && !halfResolutionBounces
    val takerMaxRetries: Int get() = takerSamplesPerPixel
}

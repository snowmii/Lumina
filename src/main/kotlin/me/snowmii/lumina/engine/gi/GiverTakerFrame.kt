package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.SkylightFrame
import me.snowmii.lumina.engine.accel.HardwareRayScene
import org.joml.Matrix4f
import org.joml.Vector3f

/** Existing raster targets and camera state consumed by fresh taker transport. */
data class GiverTakerFrame(
    val hwScene: HardwareRayScene,
    val albedo: GpuTextureView,
    val normal: GpuTextureView,
    val position: GpuTextureView,
    val specularAlbedo: GpuTextureView,
    val primaryMaterial: GpuTextureView,
    val primaryOptical: GpuTextureView,
    val geometricNormal: GpuTextureView,
    val materialNormalAo: GpuTextureView,
    val materialSpecularRoughness: GpuTextureView,
    val materialProperties: GpuTextureView,
    val blockAtlas: GpuTextureView,
    val sceneColor: GpuTextureView,
    val sceneDepth: GpuTextureView,
    val output: GpuTextureView,
    val hitDistanceOutput: GpuTextureView? = null,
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
    val giverEnabled: Boolean = true,
    val giverMaxBounces: Int = 4,
    val hollowGlass: Boolean = false,
    val blockLightIntensity: Float = 1f,
    val accelMaxDistance: Float = 64f,
    val sunSkylightThreshold: Int = 0,
)

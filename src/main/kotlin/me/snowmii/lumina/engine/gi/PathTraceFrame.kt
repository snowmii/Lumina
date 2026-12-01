package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.frame.SkylightFrame
import org.joml.Matrix4f
import org.joml.Vector3f

data class PathTraceFrame(
    val materialAtlas: GpuTextureView,
    val materialLookup: GpuTextureView,
    val blockAtlas: GpuTextureView,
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
    val skylight: SkylightFrame,
    val frameIndex: Int,
    val takerMaxBounces: Int,
    val blockLightIntensity: Float = 1f,
    val accelMaxDistance: Float = 64f,
    val transparentIor: Float = 1.5f,
    val takerSamplesPerPixel: Int = 1,
    val russianRoulette: Boolean = true,
    val specularReprojection: Matrix4f? = null,
    val anchorVersion: Long = 0L,
    val rrHistoryReset: Boolean = false,
    val neeAtScene: TerrainSections? = null,
    val dynamicEmitters: DynamicNeeAtCatalog? = null,
    val cameraInWater: Boolean = false,
    val mipBias: Float = 0f,
    val rainWetness: Float = 0f,
    val visualRevision: Long = 0L,
)

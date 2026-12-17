package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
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
    val maxBounces: Int,
    val blockLightIntensity: Float,
    val accelMaxDistance: Float,
    val transparentIor: Float,
    val samplesPerPixel: Int,
    val russianRoulette: Boolean,
    val specularReprojection: Matrix4f?,
    val anchorVersion: Long,
    val neeAtScene: TerrainSections,
    val featureLightArena: StaticLightArena,
    val dynamicEmitters: DynamicEmitters,
    val featureTextureSize: (Int) -> Int,
    val closedFeatureTextures: IntArray,
    val cameraInWater: Boolean,
    val mipBias: Float,
    val rainWetness: Float,
    val waveTicks: Float,
    val visualRevision: Long,
    val upscaling: Boolean,
)

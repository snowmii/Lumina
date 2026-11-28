package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import org.joml.Matrix4f
import org.joml.Vector3d
import org.lwjgl.vulkan.VK10

internal class ReferenceAccumulation(private val context: VulkanContext) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var width = 0
    private var height = 0
    private val projection = Matrix4f()
    private val viewToWorld = Matrix4f()
    private val camera = Vector3d(Double.NaN)
    private var settings = 0
    private var valid = false
    val progress = ReferenceProgress()

    fun invalidate() { valid = false; progress.reset() }

    fun prepare(frame: PathTraceFrame): Long {
        if (width != frame.width || height != frame.height || buffer == null) {
            val bytes = Math.multiplyExact(frame.width.toLong() * frame.height, 16L)
            val replacement = DeviceBuffer.createDeviceLocal(context.requireVkDevice(),
                bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
            buffer?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
            buffer = replacement
            width = frame.width; height = frame.height
            valid = false
        }
        val x = frame.currentSectionX * 16.0 + frame.cameraOffset.x
        val y = frame.currentSectionY * 16.0 + frame.cameraOffset.y
        val z = frame.currentSectionZ * 16.0 + frame.cameraOffset.z
        val revision = frame.neeAtScene?.sceneRevision ?: 0L
        var key = 1
        fun add(value: Int) { key = 31 * key + value }
        add(frame.takerMaxBounces); add(LuminaConfig.diffuseMaxBounces); add(frame.accelMaxDistance.toRawBits())
        add(frame.transparentIor.toRawBits()); add(frame.blockLightIntensity.toRawBits())
        add(frame.russianRoulette.hashCode());add(frame.cameraInWater.hashCode())
        add(LuminaConfig.neeAt.hashCode())
        add(LuminaConfig.tyndallEffect.hashCode()); add(LuminaConfig.tyndallLightLines.hashCode()); add(LuminaConfig.tyndallDensity.hashCode()); add(LuminaConfig.waterTyndallDensity.hashCode())
        add(LuminaConfig.neeAtCandidates); add(LuminaConfig.neeAtLocalShare)
        add(LuminaConfig.neeAtGlobalFeedback); add(LuminaConfig.neeAtHistoryDropoff.hashCode()); add(LuminaConfig.neeMaxBounce); add(LuminaConfig.referenceSamples)
        add(frame.skylight.sunDirection.hashCode()); add(frame.skylight.sunIntensity.toRawBits())
        add(frame.skylight.moonIntensity.toRawBits()); add(frame.skylight.diskAngularRadiusRadians.toRawBits())
        add(frame.viewEyeOffset.hashCode())
        add(LuminaConfig.subsurface.hashCode()); add(LuminaConfig.subsurfaceMeanFreePath.hashCode())
        add(frame.mipBias.toRawBits()); add(frame.rainWetness.toRawBits())
        progress.updateScene(revision, frame.visualRevision)
        if (!valid || projection != frame.projection || viewToWorld != frame.viewToWorld ||
            camera.x != x || camera.y != y || camera.z != z || settings != key) {
            progress.reset()
        }
        projection.set(frame.projection); viewToWorld.set(frame.viewToWorld); camera.set(x, y, z)
        settings = key
        valid = true
        return checkNotNull(buffer).handle()
    }

    fun release() {
        buffer?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        buffer = null
        invalidate()
    }

    override fun close() { buffer?.close(); buffer = null }
}

internal class ReferenceProgress {
    private var terrainRevision = Long.MIN_VALUE
    private var visualRevision = Long.MIN_VALUE
    var samples = 0
        private set
    private var warmup = 32
    val priorSamples: Int get() = if (warmup > 0) -1 else samples
    fun updateScene(terrainRevision: Long, visualRevision: Long) {
        if (this.terrainRevision == terrainRevision && this.visualRevision == visualRevision) return
        this.terrainRevision = terrainRevision
        this.visualRevision = visualRevision
        reset()
    }
    fun reset() { samples = 0; warmup = 32 }
    fun samplesThisFrame(target: Int): Int = if (warmup > 0 || samples < target) 1 else 0
    fun submitted(target: Int) {
        if (warmup > 0) warmup-- else samples += samplesThisFrame(target)
    }
}

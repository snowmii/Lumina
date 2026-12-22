package me.snowmii.lumina.gi

import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.dlss.api.RayReconstructionGuides
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.copyImageToBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.joml.Matrix4f
import org.joml.Vector3d
import org.joml.Vector3f
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.*

data class SkyLighting(
    val sunDirection: Vector3f,
    val sunIntensity: Float,
    val moonIntensity: Float,
    val sunAngularRadius: Float = 0.00465f,
)

data class PathTraceFrame(
    val materialAtlas: GpuTextureView, val materialLookup: GpuTextureView, val blockAtlas: GpuTextureView,
    val waterTexture: ImageBinding, val waveTileLog2: Int, val width: Int, val height: Int,
    val viewToWorld: Matrix4f, val projection: Matrix4f,
    val currentSectionX: Int, val currentSectionY: Int, val currentSectionZ: Int,
    val cameraOffset: Vector3f, val viewEyeOffset: Vector3f, val sky: SkyLighting,
    val frameIndex: Int, val maxBounces: Int, val blockLightIntensity: Float, val accelMaxDistance: Float,
    val transparentIor: Float, val samplesPerPixel: Int, val russianRoulette: Boolean,
    val specularReprojection: Matrix4f?, val anchorVersion: Long, val terrainSections: TerrainSections,
    val lights: SceneLightSink, val featureTextureSize: (Int) -> Int, val closedFeatureTextures: IntArray,
    val cameraInWater: Boolean, val mipBias: Float, val rainWetness: Float, val waveTicks: Float,
    val visualRevision: Long, val upscaling: Boolean,
)

data class PathTraceOutput(
    val color: ImageBinding, val width: Int, val height: Int,
    val depth: ImageBinding?, val overlayDepth: ImageBinding?, val guides: RayReconstructionGuides?,
)

class PathTraceState(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    val unusedStorage = DeviceBuffer.createDeviceLocal(device, 16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    val skyCache =
        DeviceBuffer.createDeviceLocal(device, PathTraceLayout.SKY_CACHE_BYTES, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
    val worldGrid = WorldGrid(context)
    val bounceSteps = if (BounceStepTiming.enabled) BounceStepTiming(context) else null
    val reference = ReferenceAccumulation(context)
    var lastSky: SkyLighting? = null
    private var neeAtLights: NeeAtLights? = null
    private var primaryHits: DeviceBuffer? = null
    private var primaryHitPixels = 0L
    private var queueArgsOffset = 0L
    private var queueArgsAddress = 0L
    private var hasResizePose = false
    private var resizeSecX = 0
    private var resizeSecY = 0
    private var resizeSecZ = 0
    private var resizeEyeX = 0f
    private var resizeEyeY = 0f
    private var resizeEyeZ = 0f
    private var resizeWidth = 0
    private var resizeHeight = 0
    private var resizeProjM11 = 0f

    fun needsWorldGridResize(frame: PathTraceFrame): Boolean {
        val ex = frame.cameraOffset.x + frame.viewEyeOffset.x
        val ey = frame.cameraOffset.y + frame.viewEyeOffset.y
        val ez = frame.cameraOffset.z + frame.viewEyeOffset.z
        val dx = ex - resizeEyeX
        val dy = ey - resizeEyeY
        val dz = ez - resizeEyeZ
        val m11 = frame.projection.m11()
        val moved = !hasResizePose || frame.currentSectionX != resizeSecX || frame.currentSectionY != resizeSecY ||
            frame.currentSectionZ != resizeSecZ || frame.width != resizeWidth || frame.height != resizeHeight ||
            m11 != resizeProjM11 || dx * dx + dy * dy + dz * dz > RESIZE_EPSILON_SQ
        if (moved) {
            hasResizePose = true; resizeSecX = frame.currentSectionX; resizeSecY = frame.currentSectionY; resizeSecZ =
                frame.currentSectionZ
            resizeEyeX = ex; resizeEyeY = ey; resizeEyeZ = ez; resizeWidth = frame.width; resizeHeight =
                frame.height; resizeProjM11 = m11
        }
        return moved
    }

    fun primaryHits(width: Int, height: Int): Long {
        val pixels = paddedPixels(width, height)
        primaryHits?.let { if (primaryHitPixels == pixels) return it.handle() }
        val argsOff = Math.multiplyExact(pixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL)
        val next = DeviceBuffer.createDeviceLocal(
            device,
            Math.addExact(argsOff, QUEUE_ARGS_BYTES),
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
            deviceAddress = true,
        )
        primaryHits?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        primaryHits = next; primaryHitPixels = pixels; queueArgsOffset = argsOff; queueArgsAddress =
            next.deviceAddress(device) + argsOff
        return next.handle()
    }

    fun recordQueueReset(cmd: VkCommandBuffer) {
        primaryHits?.let { buf ->
            QUEUE_RESET.clear(); cmd.transferBetweenShaders(context.shaderStages) {
            VK10.vkCmdUpdateBuffer(
                cmd,
                buf.handle(),
                queueArgsOffset,
                QUEUE_RESET,
            )
        }
        }
    }

    fun hopTraceArgsAddress(hop: Int): Long =
        queueArgsAddress + (hop - 1).toLong() * INDIRECT_SLOT_BYTES.also { require(hop in 1..MAX_BOUNCE_HOPS) { "Invalid hop $hop" } }

    fun shadowDispatchArgsBuffer(): Long = checkNotNull(primaryHits).handle()
    fun primaryShadowArgsOffset(): Long = queueArgsOffset + BOUNCE_ARGS_SLOTS.toLong() * INDIRECT_SLOT_BYTES

    fun lightsForFrame(enabled: Boolean): NeeAtLights? {
        if (enabled) return neeAtLights ?: NeeAtLights(context).also { neeAtLights = it }
        neeAtLights?.let { old -> neeAtLights = null; context.retire(context.lastSubmittedToken(), old::close) }
        return null
    }

    fun invalidate() {
        lastSky = null; hasResizePose = false; reference.invalidate(); worldGrid.invalidate(); neeAtLights?.invalidate()
    }

    override fun close() {
        neeAtLights?.close(); bounceSteps?.close(); worldGrid.close(); reference.close()
        primaryHits?.close(); skyCache.close(); unusedStorage.close()
    }

    companion object {
        const val MAX_BOUNCE_HOPS = 16
        private const val BOUNCE_ARGS_SLOTS = MAX_BOUNCE_HOPS + 1
        private const val QUEUE_ARGS_SLOTS = BOUNCE_ARGS_SLOTS + 1
        private const val INDIRECT_SLOT_BYTES = 16L
        private const val QUEUE_ARGS_BYTES = QUEUE_ARGS_SLOTS.toLong() * INDIRECT_SLOT_BYTES
        private const val RESIZE_EPSILON_SQ = 0.02f * 0.02f
        private val QUEUE_RESET =
            ByteBuffer.allocateDirect(QUEUE_ARGS_BYTES.toInt()).order(ByteOrder.nativeOrder()).asIntBuffer().apply {
                repeat(QUEUE_ARGS_SLOTS) { put(0).put(1).put(1).put(0) }; flip()
            }

        fun fitsPrimaryHits(w: Int, h: Int, range: Long): Boolean =
            paddedPixels(w, h) <= (range - QUEUE_ARGS_BYTES) / PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL

        private fun paddedPixels(w: Int, h: Int): Long = ((w + 7L) / 8L) * ((h + 7L) / 8L) * 64L
    }
}

class ReferenceProgress {
    private var terrainRev = Long.MIN_VALUE
    private var visualRev = Long.MIN_VALUE
    var samples = 0; private set
    private var warmup = 32
    val priorSamples: Int get() = if (warmup > 0) -1 else samples
    fun updateScene(tRev: Long, vRev: Long) {
        if (terrainRev != tRev || visualRev != vRev) {
            terrainRev = tRev; visualRev = vRev; reset()
        }
    }

    fun reset() {
        samples = 0; warmup = 32
    }

    fun samplesThisFrame(target: Int): Int = if (warmup > 0 || samples < target) 1 else 0
    fun submitted(target: Int) {
        if (warmup > 0) warmup-- else samples += samplesThisFrame(target)
    }
}

class ReferenceAccumulation(private val context: VulkanContext) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var width = 0
    private var height = 0
    private val projection = Matrix4f()
    private val viewToWorld = Matrix4f()
    private val camera = Vector3d(Double.NaN)
    private var settings = 0
    private var valid = false
    val progress = ReferenceProgress()

    fun invalidate() {
        valid = false; progress.reset()
    }

    fun prepare(frame: PathTraceFrame): Long {
        if (width != frame.width || height != frame.height || buffer == null) {
            val next = DeviceBuffer.createDeviceLocal(
                context.vkDevice,
                Math.multiplyExact(frame.width.toLong() * frame.height, 16L),
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                false,
            )
            buffer?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
            buffer = next; width = frame.width; height = frame.height; valid = false
        }
        val x = frame.currentSectionX * 16.0 + frame.cameraOffset.x
        val y = frame.currentSectionY * 16.0 + frame.cameraOffset.y
        val z = frame.currentSectionZ * 16.0 + frame.cameraOffset.z
        var k = 1
        fun add(v: Int) {
            k = 31 * k + v
        }
        add(frame.maxBounces); add(LuminaConfig.diffuseMaxBounces); add(frame.accelMaxDistance.toRawBits()); add(frame.transparentIor.toRawBits())
        add(frame.blockLightIntensity.toRawBits()); add(frame.russianRoulette.hashCode()); add(frame.cameraInWater.hashCode())
        add(LuminaConfig.neeAt.hashCode()); add(LuminaConfig.cellTrainingInterval); add(LuminaConfig.globalDiscoveryFloor.hashCode())
        add(LuminaConfig.neeMaxBounce); add(LuminaConfig.referenceSamples); add(frame.sky.sunDirection.hashCode())
        add(frame.sky.sunIntensity.toRawBits()); add(frame.sky.moonIntensity.toRawBits()); add(frame.viewEyeOffset.hashCode())
        add(LuminaConfig.subsurface.ordinal); add(LuminaConfig.reliefMode.ordinal); add(LuminaConfig.reliefScale.hashCode())
        add(LuminaConfig.debugView.ordinal); add(frame.mipBias.toRawBits()); add(frame.rainWetness.toRawBits())
        progress.updateScene(frame.terrainSections.revision, frame.visualRevision)
        if (!valid || projection != frame.projection || viewToWorld != frame.viewToWorld || camera.x != x || camera.y != y || camera.z != z || settings != k) progress.reset()
        projection.set(frame.projection); viewToWorld.set(frame.viewToWorld); camera.set(x, y, z); settings = k; valid = true
        return checkNotNull(buffer).handle()
    }

    fun release() {
        buffer?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }; buffer = null; invalidate()
    }

    override fun close() {
        buffer?.close(); buffer = null
    }
}

class RadianceReadback(context: VulkanContext) : AutoCloseable {
    class Frame(val rgb: FloatArray, val nonFinite: IntArray, val invalidColor: BitSet)

    private val buffer = me.snowmii.lumina.vk.pipeline.AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
    private var width = 0
    private var height = 0
    private var images = 0
    private var recorded = 0

    fun discardCompleted() = buffer.discardCompleted()
    fun size() = width to height
    fun submitted(token: CompletionToken) = buffer.onSubmitted(token)
    override fun close() = buffer.close()

    fun poll(): Frame? {
        val shorts = (buffer.pollIfComplete() ?: return null).asShortBuffer()
        val pixels = width * height
        val rgb = FloatArray(pixels * 3)
        val nf = IntArray(recorded)
        val bad = BitSet(pixels)
        for (img in 0..<recorded) {
            val base = img * pixels * 4
            for (p in 0..<pixels) for (c in 0..3) {
                val v = java.lang.Float.float16ToFloat(shorts[base + p * 4 + c])
                if (!v.isFinite()) {
                    nf[img]++; if (img == 0) bad.set(p); break
                }
                if (img == 0 && c < 3) rgb[p * 3 + c] = v
            }
        }
        return Frame(rgb, nf, bad)
    }

    fun record(cmd: VkCommandBuffer, sources: List<ImageBinding>, newWidth: Int, newHeight: Int) {
        val cap = maxOf(sources.size, images)
        if (!buffer.beginRecord(newWidth.toLong() * newHeight * 8L * cap)) return
        width = newWidth; height = newHeight; images = cap; recorded = sources.size
        cmd.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        sources.forEachIndexed { i, src ->
            cmd.copyImageToBuffer(
                src.image,
                buffer.handle,
                i.toLong() * width * height * 8L,
                width,
                height,
            )
        }
        buffer.recordHostBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
    }
}

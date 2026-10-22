package me.snowmii.lumina.engine.exposure

import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteOrder
import kotlin.math.pow

/** Meters unexposed, resolved HDR lighting. One readback in flight; never waits for the GPU. */
internal class ExposureMeter(private val context: VulkanContext) : AutoCloseable {
    private val pipeline = HardwareRayPipeline(
        context, "assets/lumina/shaders/exposure_meter.spv", SAMPLE_BINDING + 1, -1, -1,
        setOf(SAMPLE_BINDING), emptySet(),
    )
    private val samples = DeviceBuffer.create(
        context.requireVkDevice(), context.requireVkPhysicalDevice(), SAMPLE_BYTES.toLong(),
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
        VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false,
    )
    private val readback = MemoryUtil.memAlloc(SAMPLE_BYTES).order(ByteOrder.nativeOrder())
    private val sampleValues = FloatArray(SAMPLE_COUNT)
    private val scratchValues = FloatArray(SAMPLE_COUNT)
    private val scratchOrder = LongArray(SAMPLE_COUNT)
    private var pending: GpuCompletionToken? = null
    private var generation = 0L
    private var recording = false

    fun poll() {
        val token = pending ?: return
        if (!context.isComplete(token)) return
        samples.read(context.requireVkDevice(), readback.clear())
        for (i in 0 until SAMPLE_COUNT) {
            sampleValues[i] = readback.getFloat(i * Float.SIZE_BYTES)
        }
        val center = me.snowmii.lumina.LuminaConfig.centerWeight.toFloat()
        val metered = if (center > 0f) centerWeightedLuminance(sampleValues, METER_WIDTH, center, scratchOrder)
            else meteredLuminance(sampleValues, scratchValues)
        metered?.let { LuminaExposure.acceptMeteredLuminance(it, generation) }
        pending = null
    }

    fun record(
        command: VkCommandBuffer,
        albedo: ImageBinding,
        normal: ImageBinding,
        radiance: ImageBinding,
    ) {
        recording = false
        if (pending != null) return
        generation = LuminaExposure.generation
        pipeline.updateFrameBindings(albedo, normal, radiance,
            extraStorageBuffers = mapOf(SAMPLE_BINDING to StorageBufferBinding(samples.handle())))
        pipeline.dispatch(command, METER_WIDTH, METER_HEIGHT)
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT)
            VK10.vkCmdPipelineBarrier(command, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_HOST_BIT, 0, barrier, null, null)
        }
        recording = true
    }

    fun submitted(token: GpuCompletionToken) {
        if (recording) {
            pending = token
            recording = false
        }
    }

    /** The GI owner waits for device idle before closing its resources. */
    override fun close() {
        pipeline.close()
        samples.destroy(context.requireVkDevice())
        MemoryUtil.memFree(readback)
    }

    companion object {
        private const val SAMPLE_BINDING = 5
        private const val METER_WIDTH = 64
        private const val METER_HEIGHT = 36
        private const val SAMPLE_COUNT = METER_WIDTH * METER_HEIGHT
        private const val SAMPLE_BYTES = SAMPLE_COUNT * Float.SIZE_BYTES
    }
}

private const val TRIM_FRACTION = 0.05f
private const val MIN_LOG_LUMINANCE = -16f
private const val MAX_LOG_LUMINANCE = 16f

/** Trim both tails so a few sun/firefly samples or black misses cannot drive the entire view. */
internal fun meteredLuminance(
    logLuminance: FloatArray,
    scratch: FloatArray = FloatArray(logLuminance.size),
): Float? {
    val buffer = if (scratch.size >= logLuminance.size) scratch else FloatArray(logLuminance.size)
    var count = 0
    for (i in logLuminance.indices) {
        val v = logLuminance[i]
        if (v.isFinite()) {
            buffer[count++] = v
        }
    }
    if (count == 0) return null
    java.util.Arrays.sort(buffer, 0, count)
    val trim = (count * TRIM_FRACTION).toInt()
    val end = count - trim
    val validCount = end - trim
    if (validCount <= 0) return null
    var total = 0.0
    for (index in trim until end) {
        total += buffer[index].coerceIn(MIN_LOG_LUMINANCE, MAX_LOG_LUMINANCE)
    }
    return 2.0.pow(total / validCount).toFloat()
}

private const val CENTER_SIGMA = 0.2f

/**
 * [meteredLuminance] with a centre-weighted (Gaussian, sigma 0.2 of the frame) blend: weight is
 * (1 - [centerWeight]) + [centerWeight] * g(r). The same 5% trim is taken by weight from each end, so
 * looking toward a bright sky or a dark floor at the frame's edge moves exposure less.
 */
internal fun centerWeightedLuminance(
    logLuminance: FloatArray, width: Int, centerWeight: Float,
    order: LongArray = LongArray(logLuminance.size),
): Float? {
    if (width <= 0) return meteredLuminance(logLuminance)
    val height = logLuminance.size / width
    val c = centerWeight.coerceIn(0f, 1f)
    var count = 0
    for (i in 0 until width * height) {
        val v = logLuminance[i]
        if (!v.isFinite()) continue
        // Positive floats sort by their bits; the low word carries the cell index.
        val key = java.lang.Float.floatToIntBits(v.coerceIn(MIN_LOG_LUMINANCE, MAX_LOG_LUMINANCE) + 64f).toLong()
        order[count++] = (key shl 32) or i.toLong()
    }
    if (count == 0) return null
    java.util.Arrays.sort(order, 0, count)
    fun weight(i: Int): Float {
        val x = (i % width + 0.5f) / width - 0.5f
        val y = (i / width + 0.5f) / height - 0.5f
        return (1f - c) + c * kotlin.math.exp(-(x * x + y * y) / (2f * CENTER_SIGMA * CENTER_SIGMA))
    }
    var total = 0.0
    for (k in 0 until count) total += weight((order[k] and 0xffffffffL).toInt())
    val lo = total * TRIM_FRACTION
    val hi = total - lo
    var cursor = 0.0
    var sum = 0.0
    for (k in 0 until count) {
        val i = (order[k] and 0xffffffffL).toInt()
        val w = weight(i)
        val overlap = minOf(cursor + w, hi) - maxOf(cursor, lo)
        if (overlap > 0.0) sum += overlap * logLuminance[i].coerceIn(MIN_LOG_LUMINANCE, MAX_LOG_LUMINANCE)
        cursor += w
    }
    if (hi <= lo) return null
    return 2.0.pow(sum / (hi - lo)).toFloat()
}

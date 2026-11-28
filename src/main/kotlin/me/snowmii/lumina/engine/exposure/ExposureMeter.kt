package me.snowmii.lumina.engine.exposure

import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.vk.AsyncGpuReadback
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import kotlin.math.pow

internal class ExposureMeter(private val context: VulkanContext) : AutoCloseable {
    private val pipeline = HardwareRayPipeline(
        context, "assets/lumina/shaders/exposure_meter.spv", SAMPLE_BINDING + 1, -1, -1,
        setOf(SAMPLE_BINDING), emptySet(), setOf(1, 2, 3),
    )
    private val samples = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
    private val sampleValues = FloatArray(SAMPLE_COUNT)
    private val scratchValues = FloatArray(SAMPLE_COUNT)
    private val scratchOrder = LongArray(SAMPLE_COUNT)
    private val sampleBindings = HashMap<Int, StorageBufferBinding>(1)
    private var boundSampleHandle = 0L
    private var generation = 0L

    fun poll() {
        val readback = samples.pollIfComplete() ?: return
        for (i in 0 until SAMPLE_COUNT) {
            sampleValues[i] = readback.getFloat(i * Float.SIZE_BYTES)
        }
        val center = me.snowmii.lumina.LuminaConfig.centerWeight.toFloat()
        val metered = if (center > 0f) centerWeightedLuminance(sampleValues, METER_WIDTH, center, scratchOrder)
            else meteredLuminance(sampleValues, scratchValues)
        metered?.let { LuminaExposure.acceptMeteredLuminance(it, generation) }
    }

    fun record(
        command: VkCommandBuffer,
        radiance: ImageBinding,
    ) {
        if (!samples.beginRecord(SAMPLE_BYTES.toLong())) return
        generation = LuminaExposure.generation
        val handle = samples.handle
        if (handle != boundSampleHandle) {
            sampleBindings[SAMPLE_BINDING] = StorageBufferBinding(handle)
            boundSampleHandle = handle
        }
        pipeline.updateFrameBindings(null, null, radiance, extraStorageBuffers = sampleBindings)
        pipeline.dispatch(command, METER_WIDTH, METER_HEIGHT)
        samples.recordHostBarrier(command, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT)
    }

    fun submitted(token: GpuCompletionToken) = samples.onSubmitted(token)

    override fun close() {
        pipeline.close()
        samples.close()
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
        val key = java.lang.Float.floatToIntBits(v.coerceIn(MIN_LOG_LUMINANCE, MAX_LOG_LUMINANCE) + 64f).toLong()
        order[count++] = (key shl 32) or i.toLong()
    }
    if (count == 0) return null
    java.util.Arrays.sort(order, 0, count)
    fun gaussian(cells: Int) = FloatArray(cells) {
        val d = (it + 0.5f) / cells - 0.5f
        kotlin.math.exp(-d * d / (2f * CENTER_SIGMA * CENTER_SIGMA))
    }
    val columns = gaussian(width)
    val rows = gaussian(height)
    fun weight(i: Int): Float = (1f - c) + c * columns[i % width] * rows[i / width]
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

package me.snowmii.lumina.engine.exposure

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.AsyncGpuReadback
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushComputeLayout
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushDescriptors
import me.snowmii.lumina.vk.pipeline.storageBuffer
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import kotlin.math.pow

internal class ExposureMeter(context: VulkanContext) : AutoCloseable {
    private val layout = PushComputeLayout(
        context, listOf(RADIANCE_BINDING, SAMPLE_BINDING),
        listOf(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER),
    )
    private val pipeline =
        ComputePipeline(context, "assets/lumina/shaders/exposure_meter.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private val samples = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
    private val sampleValues = FloatArray(SAMPLE_COUNT)
    private val scratchOrder = LongArray(SAMPLE_COUNT)
    private var generation = 0L

    fun poll() {
        val readback = samples.pollIfComplete() ?: return
        for (i in 0 until SAMPLE_COUNT) {
            sampleValues[i] = readback.getFloat(i * Float.SIZE_BYTES)
        }
        val metered = centerWeightedLuminance(sampleValues, METER_WIDTH, CENTER_WEIGHT, scratchOrder)
        metered?.let { LuminaExposure.acceptMeteredLuminance(it, generation) }
    }

    fun record(
        command: VkCommandBuffer,
        radiance: ImageBinding,
    ) {
        if (!samples.beginRecord(SAMPLE_BYTES.toLong())) return
        generation = LuminaExposure.generation
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
        )
        pipeline.bind(command)
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout.handle, 2, null) { stack, writes ->
            writes.get().storageImage(stack, RADIANCE_BINDING, radiance.view)
            writes.get().storageBuffer(stack, SAMPLE_BINDING, samples.handle, 0L, SAMPLE_BYTES.toLong())
        }
        command.dispatchGroups(METER_WIDTH, METER_HEIGHT)
        samples.recordHostBarrier(command, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT)
    }

    fun submitted(token: CompletionToken) = samples.onSubmitted(token)

    override fun close() {
        pipeline.close()
        layout.close()
        samples.close()
    }

    companion object {
        private const val RADIANCE_BINDING = 4
        private const val SAMPLE_BINDING = 5
        private const val CENTER_WEIGHT = 0.6f
        private const val METER_WIDTH = 64
        private const val METER_HEIGHT = 36
        private const val SAMPLE_COUNT = METER_WIDTH * METER_HEIGHT
        private const val SAMPLE_BYTES = SAMPLE_COUNT * Float.SIZE_BYTES
    }
}

private const val TRIM_FRACTION = 0.05f
/** log2 of the smallest positive value the rgba16f radiance image holds. */
internal const val SMALLEST_RADIANCE_LOG2 = -24f
private const val MIN_LOG_LUMINANCE = SMALLEST_RADIANCE_LOG2
private const val MAX_LOG_LUMINANCE = 16f

private const val CENTER_SIGMA = 0.2f

internal fun centerWeightedLuminance(
    logLuminance: FloatArray, width: Int, centerWeight: Float,
    order: LongArray = LongArray(logLuminance.size),
): Float? {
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

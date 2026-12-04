package me.snowmii.lumina.debug

import me.snowmii.lumina.vk.commands.copyImageToBuffer
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.commands.GpuBarriers
import me.snowmii.lumina.vk.device.GpuCompletionToken
import me.snowmii.lumina.vk.device.ImageBinding
import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.device.imageBindingOf
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal data class BenchFrameMeta(
    val tag: String,
    val index: Int,
    val width: Int,
    val height: Int,
    val vkFormat: Int,
    val bytesPerPixel: Int,
    val file: String,
)

internal data class BenchRawStats(
    var frames: Int = 0,
    var invalidFrames: Int = 0,
    var invalidColorPx: Long = 0,
    var invalidNormalPx: Long = 0,
    var invalidDiffusePx: Long = 0,
    var invalidSpecularPx: Long = 0,
)

internal class BenchReadback(private val context: VulkanContext) : AutoCloseable {
    private class Slot(val buffer: DeviceBuffer, val mapped: ByteBuffer) {
        var token: GpuCompletionToken? = null
        var onComplete: ((ByteBuffer) -> Unit)? = null
        var byteLength: Int = 0
    }

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread.ofPlatform().daemon(true).name("lumina-bench-io").unstarted(r)
    }
    private val pendingIo = ArrayList<Future<*>>()
    private val postSlots = arrayOfNulls<Slot>(POST_RING_SIZE)
    private val rawSlots = arrayOfNulls<Slot>(RAW_RING_SIZE)
    private var postCursor = 0
    private var rawCursor = 0

    fun recordPostDlss(target: GpuTextureView, outFile: Path, onMeta: (BenchFrameMeta) -> Unit): Boolean {
        val binding = imageBindingOf(target) ?: return false
        val bpp = bytesPerPixel(binding.format) ?: return false
        val width = target.getWidth(0)
        val height = target.getHeight(0)
        if (width <= 0 || height <= 0) return false
        val bytes = width.toLong() * height * bpp
        val slot = acquireSlot(postSlots, postCursor, bytes) ?: return false
        postCursor = (postCursor + 1) % postSlots.size

        val cmd = context.allocateRecordingCommandBuffer()
        GpuBarriers.memory(
            cmd,
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        cmd.copyImageToBuffer(binding.image, slot.buffer.handle(), 0L, width, height)
        GpuBarriers.memory(
            cmd,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_HOST_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_HOST_READ_BIT,
        )
        val token = context.enqueueOnEngineEncoder(cmd)
        slot.byteLength = bytes.toInt()
        slot.token = token
        val meta = BenchFrameMeta(outFile.fileName.toString(), 0, width, height, binding.format, bpp, outFile.fileName.toString())
        slot.onComplete = { buf ->
            val copy = ByteArray(slot.byteLength)
            buf.position(0).limit(slot.byteLength)
            buf.get(copy)
            enqueueWrite(outFile, copy)
            onMeta(meta)
        }
        return true
    }

    fun recordRawAndGuides(
        cmd: VkCommandBuffer,
        width: Int,
        height: Int,
        sources: List<Pair<String, ImageBinding>>,
        outDir: Path,
        prefix: String,
        stats: BenchRawStats,
        onFiles: (List<BenchFrameMeta>) -> Unit,
    ): ((GpuCompletionToken) -> Unit)? {
        if (width <= 0 || height <= 0 || sources.isEmpty()) return null
        val specs = ArrayList<Triple<String, ImageBinding, Int>>(sources.size)
        var totalBytes = 0L
        for ((name, binding) in sources) {
            val bpp = bytesPerPixel(binding.format) ?: continue
            specs += Triple(name, binding, bpp)
            totalBytes += width.toLong() * height * bpp
        }
        if (specs.isEmpty() || totalBytes > Int.MAX_VALUE) return null
        val slot = acquireSlot(rawSlots, rawCursor, totalBytes) ?: return null
        rawCursor = (rawCursor + 1) % rawSlots.size

        GpuBarriers.memory(
            cmd,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        var offset = 0L
        for ((_, binding, bpp) in specs) {
            cmd.copyImageToBuffer(binding.image, slot.buffer.handle(), offset, width, height)
            offset += width.toLong() * height * bpp
        }
        GpuBarriers.memory(
            cmd,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_HOST_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_HOST_READ_BIT,
        )
        slot.byteLength = totalBytes.toInt()
        slot.onComplete = { buf ->
            val metas = ArrayList<BenchFrameMeta>(specs.size)
            var cursor = 0
            var frameInvalid = false
            for ((name, binding, bpp) in specs) {
                val len = width * height * bpp
                val copy = ByteArray(len)
                buf.position(cursor).limit(cursor + len)
                buf.get(copy)
                cursor += len
                val bad = countNonFinite(copy, binding.format)
                if (bad > 0) {
                    frameInvalid = true
                    when (name) {
                        "raw_hdr" -> stats.invalidColorPx += bad
                        "normal_roughness" -> stats.invalidNormalPx += bad
                        "diffuse_albedo" -> stats.invalidDiffusePx += bad
                        "specular_albedo" -> stats.invalidSpecularPx += bad
                    }
                }
                val fileName = "${prefix}_${name}.bin"
                enqueueWrite(outDir.resolve(fileName), copy)
                metas += BenchFrameMeta(name, 0, width, height, binding.format, bpp, fileName)
            }
            stats.frames++
            if (frameInvalid) stats.invalidFrames++
            onFiles(metas)
        }
        return { token ->
            slot.token = token
        }
    }

    fun recordRawHdrCallback(
        cmd: VkCommandBuffer,
        width: Int,
        height: Int,
        source: ImageBinding,
        onRgb: (FloatArray, Int, Int) -> Unit,
    ): ((GpuCompletionToken) -> Unit)? {
        if (width <= 0 || height <= 0 || source.format != VK10.VK_FORMAT_R16G16B16A16_SFLOAT) return null
        val bytes = width.toLong() * height * 8L
        val slot = acquireSlot(rawSlots, rawCursor, bytes) ?: return null
        rawCursor = (rawCursor + 1) % rawSlots.size
        GpuBarriers.memory(
            cmd,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        cmd.copyImageToBuffer(source.image, slot.buffer.handle(), 0L, width, height)
        GpuBarriers.memory(
            cmd,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_HOST_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_HOST_READ_BIT,
        )
        slot.byteLength = bytes.toInt()
        slot.onComplete = { buf ->
            val shorts = buf.position(0).limit(slot.byteLength).asShortBuffer()
            val pixels = width * height
            val rgb = FloatArray(pixels * 3)
            for (p in 0 until pixels) {
                rgb[p * 3] = java.lang.Float.float16ToFloat(shorts[p * 4])
                rgb[p * 3 + 1] = java.lang.Float.float16ToFloat(shorts[p * 4 + 1])
                rgb[p * 3 + 2] = java.lang.Float.float16ToFloat(shorts[p * 4 + 2])
            }
            onRgb(rgb, width, height)
        }
        return { token -> slot.token = token }
    }

    fun writeBytesAsync(path: Path, data: ByteArray) = enqueueWrite(path, data)

    fun poll() {
        pollRing(postSlots)
        pollRing(rawSlots)
        pendingIo.removeIf { it.isDone }
    }

    fun hasPendingGpu(): Boolean =
        postSlots.any { it?.token != null } || rawSlots.any { it?.token != null }

    fun flushIo() {
        poll()
        for (f in pendingIo) runCatching { f.get() }
        pendingIo.clear()
    }

    private fun pollRing(ring: Array<Slot?>) {
        for (slot in ring) {
            val token = slot?.token ?: continue
            if (!context.isComplete(token)) continue
            slot.token = null
            val callback = slot.onComplete
            slot.onComplete = null
            callback?.invoke(slot.mapped)
        }
    }

    private fun acquireSlot(ring: Array<Slot?>, index: Int, requiredBytes: Long): Slot? {
        pollRing(ring)
        val existing = ring[index]
        if (existing != null) {
            if (existing.token != null) return null
            if (existing.buffer.size() >= requiredBytes) return existing
            existing.buffer.close()
        }
        val buf = DeviceBuffer.createHostVisible(
            context.requireVkDevice(), requiredBytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true,
        )
        val mapped = MemoryUtil.memByteBuffer(buf.mappedAddress(), requiredBytes.toInt()).order(ByteOrder.nativeOrder())
        return Slot(buf, mapped).also { ring[index] = it }
    }

    private fun enqueueWrite(path: Path, data: ByteArray) {
        pendingIo += io.submit {
            Files.createDirectories(path.parent)
            FileChannel.open(
                path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
            ).use { ch ->
                val bb = ByteBuffer.wrap(data)
                while (bb.hasRemaining()) ch.write(bb)
            }
        }
    }

    override fun close() {
        flushIo()
        io.shutdown()
        for (i in postSlots.indices) {
            postSlots[i]?.buffer?.close()
            postSlots[i] = null
        }
        for (i in rawSlots.indices) {
            rawSlots[i]?.buffer?.close()
            rawSlots[i] = null
        }
    }

    companion object {
        private const val POST_RING_SIZE = 4
        private const val RAW_RING_SIZE = 3

        fun bytesPerPixel(vkFormat: Int): Int? = when (vkFormat) {
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            VK10.VK_FORMAT_R8G8B8A8_SRGB,
            VK10.VK_FORMAT_B8G8R8A8_UNORM,
            VK10.VK_FORMAT_B8G8R8A8_SRGB,
            VK10.VK_FORMAT_R32_SFLOAT,
            VK10.VK_FORMAT_R16G16_SFLOAT,
            -> 4
            VK10.VK_FORMAT_R16G16B16A16_SFLOAT -> 8
            VK10.VK_FORMAT_R8_UNORM -> 1
            else -> null
        }

        private fun countNonFinite(bytes: ByteArray, vkFormat: Int): Long {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var bad = 0L
            when (vkFormat) {
                VK10.VK_FORMAT_R16G16B16A16_SFLOAT -> {
                    val shorts = bb.asShortBuffer()
                    val pixels = shorts.limit() / 4
                    for (p in 0 until pixels) {
                        for (c in 0..3) {
                            val v = java.lang.Float.float16ToFloat(shorts[p * 4 + c])
                            if (!v.isFinite()) {
                                bad++
                                break
                            }
                        }
                    }
                }
                VK10.VK_FORMAT_R32_SFLOAT -> {
                    val floats = bb.asFloatBuffer()
                    for (i in 0 until floats.limit()) {
                        if (!floats[i].isFinite()) bad++
                    }
                }
            }
            return bad
        }
    }
}

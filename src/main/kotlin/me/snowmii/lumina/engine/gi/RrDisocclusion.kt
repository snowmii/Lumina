package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.joml.Matrix4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkFormatProperties
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.slf4j.LoggerFactory

/** No transport queries. One queue orders immutable previous-surface reads before current-surface writes. */
internal class RrDisocclusion(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private var storage: Storage? = null
    private var pipeline: HardwareRayPipeline? = null
    private var previous: Camera? = null
    private var pending: Camera? = null
    private var allocationWarning = false
    private val limits by lazy {
        MemoryStack.stackPush().use { stack ->
            val properties = VkPhysicalDeviceProperties.calloc(stack)
            vkGetPhysicalDeviceProperties(context.requireVkPhysicalDevice(), properties)
            val format = VkFormatProperties.calloc(stack)
            vkGetPhysicalDeviceFormatProperties(context.requireVkPhysicalDevice(), VK_FORMAT_R8G8B8A8_UNORM, format)
            Limits(Integer.toUnsignedLong(properties.limits().maxStorageBufferRange()),
                properties.limits().maxImageDimension2D(),
                format.optimalTilingFeatures() and VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT != 0)
        }
    }

    fun record(command: VkCommandBuffer, frame: GiverTakerFrame, depth: ImageBinding,
        diffuse: ImageBinding, optical: ImageBinding, geometricNormal: ImageBinding, descriptorSlot: Int): ImageBinding? {
        // A recorded but unsubmitted pass must never become previous history.
        if (pending != null) invalidate()
        if (frame.specularReprojection == null) {
            invalidate()
            return null
        }
        require(descriptorSlot in 0 until HardwareRayPipeline.SETTINGS_RING)
        val current = Camera(frame)
        val bytes = storageBytes(frame.width, frame.height)
        val historyBytes = bytes?.let { it / BYTES_PER_PIXEL * HISTORY_BYTES_PER_PIXEL }
        if (historyBytes == null || historyBytes > limits.depthBytes || !limits.maskStorage ||
            frame.width > limits.dimension || frame.height > limits.dimension) {
            unavailable("RR disocclusion storage exceeds device or 64 MiB limit")
            return null
        }
        if (storage?.width != frame.width || storage?.height != frame.height) {
            val replacement = try {
                allocate(frame.width, frame.height, historyBytes)
            } catch (failure: IllegalStateException) {
                // Shader/pipeline/submission failures are not allocation fallbacks.
                if (!isAllocationFailure(failure)) throw failure
                unavailable("RR disocclusion allocation unavailable", failure)
                return null
            }
            val old = storage
            storage = replacement
            if (old != null) retire(old)
            invalidate()
        }
        val target = checkNotNull(storage)
        val activePipeline = pipeline ?: HardwareRayPipeline(context,
            "assets/lumina/shaders/rr_disocclusion.spv", 8, -1, -1, setOf(5), emptySet())
            .also { pipeline = it }
        val prior = previous?.takeIf {
            !frame.rrHistoryReset && it.width == current.width && it.height == current.height &&
                current.index.toLong() == it.index.toLong() + 1
        }
        val transform = prior?.let { currentToPrevious(it, current) } ?: Matrix4f()
        MemoryStack.stackPush().use { stack ->
            val settings = stack.calloc(HardwareRayPipeline.SETTINGS_SIZE)
            transform.get(0, settings)
            prior?.let { Matrix4f(it.viewToWorld).mul(Matrix4f(it.projection).invert()).get(64, settings) }
            current.viewToWorld.get(128, settings)
            settings.putInt(192, frame.width).putInt(196, frame.height).putInt(200, if (prior != null) 1 else 0)
            activePipeline.writeSettings(settings, descriptorSlot)
        }
        activePipeline.updateFrameBindings(depth, diffuse, target.binding,
            extraTextures = listOf(optical, geometricNormal),
            extraStorageBuffers = mapOf(5 to StorageBufferBinding(target.depth.handle(), size = historyBytes)))
        // Discard old mask, including after an abandoned recording. No layout state advances on record.
        MemoryStack.stackPush().use { stack ->
            val image = VkImageMemoryBarrier.calloc(1, stack)
            image[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(target.binding.image)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            image[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, image)
        }
        barrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT)
        activePipeline.dispatch(command, frame.width, frame.height, phase = 0)
        // Required cross-pixel read -> write dependency. Never fuse these phases.
        barrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT)
        activePipeline.dispatch(command, frame.width, frame.height, phase = 1)
        barrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
        pending = current
        return target.binding
    }

    fun submitted(token: GpuCompletionToken) {
        // Validate token ownership before publishing copied transforms.
        context.isComplete(token)
        val recorded = pending ?: return
        previous = recorded
        pending = null
    }

    fun invalidate() {
        previous = null
        pending = null
    }

    private fun allocate(width: Int, height: Int, depthBytes: Long): Storage {
        // HardwareRayOutput.ensure is destructive: use a fresh owner before replacing committed storage.
        val image = HardwareRayOutput(context, VK_FORMAT_R8G8B8A8_UNORM)
        var buffer: DeviceBuffer? = null
        try {
            val binding = image.ensure(width, height)
            buffer = DeviceBuffer.createDeviceLocal(device, context.requireVkPhysicalDevice(), depthBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
                    VK_BUFFER_USAGE_TRANSFER_DST_BIT, false)
            return Storage(width, height, image, binding, buffer)
        } catch (failure: Throwable) {
            try { buffer?.destroy(device) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            try { image.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun unavailable(message: String, failure: Throwable? = null) {
        invalidate()
        if (!allocationWarning) {
            LoggerFactory.getLogger(RrDisocclusion::class.java).warn(message, failure)
            allocationWarning = true
        }
    }

    private fun retire(old: Storage) {
        // Latest engine enqueue includes consumer use, not only this producer's submit.
        context.retire(context.lastSubmittedToken()) {
            old.depth.destroy(device)
            old.image.close()
        }
    }

    override fun close() {
        val old = storage
        val oldPipeline = pipeline
        storage = null
        pipeline = null
        invalidate()
        if (old != null) retire(old)
        if (oldPipeline != null) context.retire(context.lastSubmittedToken()) { oldPipeline.close() }
    }

    private data class Limits(val depthBytes: Long, val dimension: Int, val maskStorage: Boolean)
    private data class Storage(val width: Int, val height: Int, val image: HardwareRayOutput,
        val binding: ImageBinding, val depth: DeviceBuffer)

    /** Copied rendered matrices, including jitter. Camera subtraction happens in double before float conversion. */
    internal class Camera(frame: GiverTakerFrame) {
        val projection = Matrix4f(frame.projection)
        val viewToWorld = Matrix4f(frame.viewToWorld)
        val x = frame.currentSectionX * 16.0 + frame.cameraOffset.x
        val y = frame.currentSectionY * 16.0 + frame.cameraOffset.y
        val z = frame.currentSectionZ * 16.0 + frame.cameraOffset.z
        val width = frame.width
        val height = frame.height
        val index = frame.frameIndex
    }

    companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
        const val HISTORY_BYTES_PER_PIXEL = 8L // FP32 device depth + packed world geometric normal.
        const val BYTES_PER_PIXEL = HISTORY_BYTES_PER_PIXEL + 4L // RGBA8 rejection mask.

        internal fun storageBytes(width: Int, height: Int): Long? {
            if (width <= 0 || height <= 0) return null
            val pixels = width.toLong() * height
            return if (pixels <= MAX_BYTES / BYTES_PER_PIXEL) pixels * BYTES_PER_PIXEL else null
        }

        internal fun currentToPrevious(previous: Camera, current: Camera): Matrix4f =
            Matrix4f(previous.projection).mul(Matrix4f(previous.viewToWorld).invert())
                .translate((current.x - previous.x).toFloat(), (current.y - previous.y).toFloat(),
                    (current.z - previous.z).toFloat())
                .mul(current.viewToWorld).mul(Matrix4f(current.projection).invert())

        private fun isAllocationFailure(failure: IllegalStateException): Boolean {
            val message = failure.message ?: return false
            return message.startsWith("No suitable Vulkan memory type") ||
                listOf(VK_ERROR_OUT_OF_HOST_MEMORY, VK_ERROR_OUT_OF_DEVICE_MEMORY, VK_ERROR_FORMAT_NOT_SUPPORTED)
                    .any { message.endsWith("failed with VkResult $it") }
        }

        private fun barrier(command: VkCommandBuffer, srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int) {
            MemoryStack.stackPush().use { stack ->
                val barrier = VkMemoryBarrier.calloc(1, stack)
                barrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(srcAccess).dstAccessMask(dstAccess)
                vkCmdPipelineBarrier(command, srcStage, dstStage, 0, barrier, null, null)
            }
        }
    }
}

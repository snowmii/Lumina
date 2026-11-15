package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.frame.Skylight
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import org.joml.Matrix4f
import org.joml.Vector3f
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteOrder
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val unusedView = object : GpuTextureView {
    override fun isClosed() = false
    override fun texture(): GpuTexture = error("Not consumed by RR mask producer")
    override fun baseMipLevel() = 0
    override fun mipLevels() = 1
    override fun getWidth(level: Int) = 64
    override fun getHeight(level: Int) = 64
    override fun close() {}
}

private fun rrFrame(index: Int, width: Int = 64, height: Int = 64) = PathTraceFrame(
    unusedView, unusedView, unusedView, width, height, Matrix4f(), Matrix4f(),
    0, 0, 0, Vector3f(), Vector3f(), Vector3f(), Skylight.NO_SKYLIGHT, index, 1,
    specularReprojection = Matrix4f())

internal object RrDisocclusionVulkanChecks {
    private const val EMISSIVE_GUIDE_ALPHA = 0.75f

    fun runWithInputs(context: VulkanContext, discard: (VkCommandBuffer) -> Unit,
        withPendingTokens: (() -> Unit) -> Unit) {
        val cleanup = ArrayDeque<() -> Unit>()
        try {
            val inputs = RasterInputs(context, cleanup)
            run(context, inputs.depth, inputs.diffuse, inputs::initialize, discard, withPendingTokens)
        } finally { cleanup.forEach { it() } }
    }

    private fun input(context: VulkanContext, cleanup: ArrayDeque<() -> Unit>): ImageBinding =
        MemoryStack.stackPush().use { stack ->
            val device = context.requireVkDevice()
            val handle = stack.mallocLong(1)
            val info = org.lwjgl.vulkan.VkImageCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R32G32B32A32_SFLOAT).mipLevels(1).arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_STORAGE_BIT)
            info.extent().set(64, 64, 1)
            assertEquals(VK_SUCCESS, vkCreateImage(device, info, null, handle))
            val image = handle[0]
            val requirements = org.lwjgl.vulkan.VkMemoryRequirements.calloc(stack)
            vkGetImageMemoryRequirements(device, image, requirements)
            val allocation = org.lwjgl.vulkan.VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO).allocationSize(requirements.size())
                .memoryTypeIndex(me.snowmii.lumina.vk.VulkanMemory.findMemoryType(
                    context.requireVkPhysicalDevice(), requirements.memoryTypeBits(),
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
            assertEquals(VK_SUCCESS, vkAllocateMemory(device, allocation, null, handle))
            val memory = handle[0]
            cleanup.addFirst { vkDestroyImage(device, image, null); vkFreeMemory(device, memory, null) }
            assertEquals(VK_SUCCESS, vkBindImageMemory(device, image, memory, 0))
            val viewInfo = org.lwjgl.vulkan.VkImageViewCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO).image(image).viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(VK_FORMAT_R32G32B32A32_SFLOAT)
            viewInfo.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            assertEquals(VK_SUCCESS, vkCreateImageView(device, viewInfo, null, handle))
            val view = handle[0]
            cleanup.addFirst { vkDestroyImageView(device, view, null) }
            ImageBinding(view, image, VK_FORMAT_R32G32B32A32_SFLOAT)
        }

    internal class RasterInputs(private val context: VulkanContext, private val cleanup: ArrayDeque<() -> Unit>) {
        private val device = context.requireVkDevice()
        val depth = input(context, cleanup)
        val diffuse = input(context, cleanup)
        private val staging = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), 64L * 64 * 16,
            VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
            .also { buffer -> cleanup.addFirst { buffer.destroy(device) } }
        private val host = MemoryUtil.memAlloc(64 * 64 * 16).order(ByteOrder.nativeOrder())
            .also { buffer -> cleanup.addFirst { MemoryUtil.memFree(buffer) } }
        private val initialized = HashSet<Long>()

        fun diffuseArrayView(): ImageBinding = MemoryStack.stackPush().use { stack ->
            val handle = stack.mallocLong(1)
            val info = org.lwjgl.vulkan.VkImageViewCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(diffuse.image).viewType(VK_IMAGE_VIEW_TYPE_2D_ARRAY).format(diffuse.format)
            info.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            assertEquals(VK_SUCCESS, vkCreateImageView(device, info, null, handle))
            val view = handle[0]
            cleanup.addFirst { vkDestroyImageView(device, view, null) }
            ImageBinding(view, diffuse.image, diffuse.format)
        }

        fun initialize(squareAlpha: Float) {
            fill { floatArrayOf(0.5f, 0f, 0f, 0f) }
            upload(depth)
            fill { square -> floatArrayOf(1f, 1f, 1f, if (square) squareAlpha else 1f) }
            upload(diffuse)
        }

        private fun fill(texel: (Boolean) -> FloatArray) {
            host.clear()
            for (y in 0 until 64) for (x in 0 until 64) texel(x in 16..31 && y in 16..31).forEach(host::putFloat)
            host.flip()
            staging.write(device, host)
        }

        private fun upload(image: ImageBinding) {
            MemoryStack.stackPush().use { stack ->
                val command = context.allocateRecordingCommandBuffer()
                val barrier = org.lwjgl.vulkan.VkImageMemoryBarrier.calloc(1, stack)
                barrier[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image.image)
                    .oldLayout(if (initialized.add(image.image)) VK_IMAGE_LAYOUT_UNDEFINED
                        else VK_IMAGE_LAYOUT_GENERAL)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                barrier[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
                vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, barrier)
                val copy = VkBufferImageCopy.calloc(1, stack)
                copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
                copy[0].imageExtent().set(64, 64, 1)
                vkCmdCopyBufferToImage(command, staging.handle(), image.image, VK_IMAGE_LAYOUT_GENERAL, copy)
                barrier[0].oldLayout(VK_IMAGE_LAYOUT_GENERAL).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT)
                vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier)
                context.enqueueOnEngineEncoder(command)
            }
        }
    }

    private fun run(context: VulkanContext, depth: ImageBinding, diffuse: ImageBinding,
        initialize: (Float) -> Unit, discard: (VkCommandBuffer) -> Unit,
        withPendingTokens: (() -> Unit) -> Unit) {
        val device = context.requireVkDevice()
        val producer = RrDisocclusion(context)
        val readback = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), 64L * 64 * 4,
            VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
        fun barrier(command: VkCommandBuffer, srcStage: Int, dstStage: Int, src: Int, dst: Int) {
            MemoryStack.stackPush().use { stack ->
                val b = VkMemoryBarrier.calloc(1, stack)
                b[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(src).dstAccessMask(dst)
                vkCmdPipelineBarrier(command, srcStage, dstStage, 0, b, null, null)
            }
        }
        fun record(command: VkCommandBuffer, frame: PathTraceFrame) =
            producer.record(command, frame, depth, diffuse, frame.frameIndex % HardwareRayPipeline.SETTINGS_RING)
        fun copyOut(command: VkCommandBuffer, image: ImageBinding, frame: PathTraceFrame) {
            MemoryStack.stackPush().use { stack ->
                barrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT)
                val copy = VkBufferImageCopy.calloc(1, stack)
                copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
                copy[0].imageExtent().set(frame.width, frame.height, 1)
                vkCmdCopyImageToBuffer(command, image.image, VK_IMAGE_LAYOUT_GENERAL, readback.handle(), copy)
                barrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT or VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT or VK_ACCESS_MEMORY_READ_BIT)
            }
        }
        fun mask(frame: PathTraceFrame): ByteArray {
            val command = context.allocateRecordingCommandBuffer()
            val image = checkNotNull(record(command, frame))
            context.enqueueOnEngineEncoder(command)
            val copyCommand = context.allocateRecordingCommandBuffer()
            copyOut(copyCommand, image, frame)
            context.enqueueOnEngineEncoder(copyCommand)
            val host = MemoryUtil.memAlloc(frame.width * frame.height * 4)
            try {
                readback.read(device, host)
                return ByteArray(host.remaining()).also { host.get(it) }
            } finally { MemoryUtil.memFree(host) }
        }
        fun expect(data: ByteArray, x: Int, y: Int, reject: Boolean) {
            assertEquals(if (reject) 255 else 0, data[(y * 64 + x) * 4].toInt() and 255, "mask($x,$y)")
            for (channel in 1..3) assertEquals(0, data[(y * 64 + x) * 4 + channel].toInt())
        }
        fun field(name: String): Any? = RrDisocclusion::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(producer)
        try {
            initialize(1f)
            assertTrue(mask(rrFrame(0)).all { it == 0.toByte() })
            initialize(EMISSIVE_GUIDE_ALPHA)
            val emissive = mask(rrFrame(1))
            for (y in 0 until 64) for (x in 0 until 64) expect(emissive, x, y, x in 16..31 && y in 16..31)
            initialize(0f)
            assertTrue(mask(rrFrame(2)).all { it == 0.toByte() })
            val retained = field("storage")
            val rejected = context.allocateRecordingCommandBuffer()
            assertNull(record(rejected, rrFrame(3, 1 shl 20, 64)))
            assertEquals(retained, field("storage"))
            discard(rejected)
            withPendingTokens {
                for (frame in listOf(rrFrame(4), rrFrame(5, 32, 32))) {
                    val command = context.allocateRecordingCommandBuffer()
                    val binding = checkNotNull(record(command, frame))
                    val produced = context.enqueueOnEngineEncoder(command)
                    val consumer = context.allocateRecordingCommandBuffer()
                    copyOut(consumer, binding, frame)
                    val consumed = context.enqueueOnEngineEncoder(consumer)
                    assertTrue(consumed.value() > produced.value())
                    assertTrue(!context.isComplete(consumed))
                }
                assertNotSame(retained, field("storage"))
                producer.close()
                assertNull(field("storage"))
            }
            println("GPU RR emissive mask: emissive square flagged, plain and invalid guides clear, " +
                "oversize frames keep storage, resize and close retire behind pending consumers")
        } finally { producer.close(); readback.destroy(device) }
    }
}

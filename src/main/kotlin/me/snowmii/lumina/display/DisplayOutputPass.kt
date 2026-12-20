package me.snowmii.lumina.display

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.commands.copyImage
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushComputeLayout
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.createSampler
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import me.snowmii.lumina.vk.pipeline.pushDescriptors
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageBlit

interface DisplayFrameSource {
    val displayOutput: DisplayOutputPass?
    fun worldLinearView(): Long
}

class DisplayOutputPass(private val context: VulkanContext) : AutoCloseable {
    enum class Mode(val specId: Int, val pq10Destination: Boolean) {
        COMPOSITE_SDR(0, pq10Destination = false),
        COMPOSITE_HDR(1, pq10Destination = true),
        UI_ONLY_HDR(2, pq10Destination = true),
        FG_HUDLESS_SDR(3, pq10Destination = false),
        FG_HUDLESS_HDR(4, pq10Destination = true),
        FG_UI_HDR(5, pq10Destination = false),
    }

    private val device = context.requireVkDevice()
    private val layout = PushComputeLayout(
        context,
        listOf(0, 1, 2),
        listOf(
            VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
        ),
        PUSH_BYTES,
    )
    private val rgba8Pipeline = ComputePipeline(context, "assets/lumina/shaders/present_encode.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private val pq10Pipeline = ComputePipeline(context, "assets/lumina/shaders/present_encode_pq10.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private val linearSampler = context.createSampler(VK10.VK_FILTER_LINEAR)
    private val staging = ResizableImage(
        context = context,
        usage = VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        dstStage = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        dstAccess = VK10.VK_ACCESS_SHADER_WRITE_BIT,
    )

    fun encode(
        command: VkCommandBuffer,
        mode: Mode,
        destinationView: Long,
        width: Int,
        height: Int,
        worldLinearView: Long = VK10.VK_NULL_HANDLE,
        uiView: Long = VK10.VK_NULL_HANDLE,
        paperWhiteNits: Float = HdrDisplay.effectivePaperWhiteNits(),
        headroom: Float = 1f,
        dither: Boolean = false,
        swapRedBlue: Boolean = false,
    ) {
        require(worldLinearView != VK10.VK_NULL_HANDLE || uiView != VK10.VK_NULL_HANDLE) { "Display encode needs an input view" }
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        val pipeline = if (mode.pq10Destination) pq10Pipeline else rgba8Pipeline
        pipeline.bind(command, mode.specId)
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout.handle, 3, null) { stack, writes ->
            writes.get().combinedImage(stack, 0, worldLinearView.orElse(uiView), linearSampler)
            writes.get().combinedImage(stack, 1, uiView.orElse(worldLinearView), linearSampler)
            writes.get().storageImage(stack, 2, destinationView)
        }
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                layout.handle,
                stack.malloc(PUSH_BYTES)
                    .putFloat(0, paperWhiteNits)
                    .putFloat(4, headroom)
                    .putInt(8, (if (dither) FLAG_DITHER else 0) or (if (swapRedBlue) FLAG_SWAP_RB else 0)),
            )
        }
        command.dispatchGroups((width + GROUP_SIZE - 1) / GROUP_SIZE, (height + GROUP_SIZE - 1) / GROUP_SIZE)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
        )
    }

    fun encodeToSwapchainImage(
        command: VkCommandBuffer,
        mode: Mode,
        worldLinearView: Long,
        uiView: Long,
        swapchainImage: Long,
        swapchainFormat: Int,
        width: Int,
        height: Int,
        paperWhiteNits: Float,
        headroom: Float = 1f,
        dither: Boolean = true,
    ) {
        val targetFormat = if (mode.pq10Destination) HdrDisplay.HDR_SWAPCHAIN_FORMAT else VK10.VK_FORMAT_R8G8B8A8_UNORM
        val target = staging.ensure(command, width, height, targetFormat)
        encode(
            command, mode, target.view, width, height,
            worldLinearView = worldLinearView,
            uiView = uiView,
            paperWhiteNits = paperWhiteNits,
            headroom = headroom,
            dither = dither,
            swapRedBlue = !mode.pq10Destination && isBgraFormat(swapchainFormat),
        )
        command.copyImage(
            target.image,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            swapchainImage,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            width,
            height,
        )
    }

    fun copySrgbFlipped(
        command: VkCommandBuffer,
        sourceImage: Long,
        destinationImage: Long,
        width: Int,
        height: Int,
    ) {
        MemoryStack.stackPush().use { stack ->
            val region = VkImageBlit.calloc(1, stack)
            region[0].srcSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region[0].srcOffsets(0).set(0, 0, 0)
            region[0].srcOffsets(1).set(width, height, 1)
            region[0].dstSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region[0].dstOffsets(0).set(0, height, 0)
            region[0].dstOffsets(1).set(width, 0, 1)
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_MEMORY_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            )
            VK10.vkCmdBlitImage(
                command,
                sourceImage,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                destinationImage,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                region,
                VK10.VK_FILTER_NEAREST,
            )
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            )
        }
    }

    fun retireStaging() {
        staging.retire()
    }

    override fun close() {
        staging.close()
        VK10.vkDestroySampler(device, linearSampler, null)
        pq10Pipeline.close()
        rgba8Pipeline.close()
        layout.close()
    }

    companion object {
        @Volatile
        var frameSource: DisplayFrameSource? = null

        private const val FLAG_DITHER = 1
        private const val FLAG_SWAP_RB = 2
        private const val GROUP_SIZE = 8
        private const val PUSH_BYTES = 3 * Int.SIZE_BYTES

        private fun Long.orElse(other: Long): Long = if (this != VK10.VK_NULL_HANDLE) this else other

        private fun isBgraFormat(format: Int): Boolean =
            format == VK10.VK_FORMAT_B8G8R8A8_UNORM || format == VK10.VK_FORMAT_B8G8R8A8_SRGB
    }
}

package me.snowmii.lumina.frame

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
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
import org.lwjgl.vulkan.VkImageCopy

internal class HdrOutputPass(context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val layout = PushComputeLayout(
        context,
        listOf(0, 1),
        listOf(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
        PUSH_BYTES,
    )
    private val pq10Pipeline = ComputePipeline(context, "assets/lumina/shaders/hdr_encode.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private val uiPq8Pipeline = ComputePipeline(context, "assets/lumina/shaders/hdr_encode_ui.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private val linearSampler = context.createSampler(VK10.VK_FILTER_LINEAR)
    private var staging: GpuImage? = null
    private var stagingWidth = 0
    private var stagingHeight = 0

    fun encodeToSwapchain(
        command: VkCommandBuffer,
        sourceView: Long,
        swapchainImage: Long,
        width: Int,
        height: Int,
        paperWhiteNits: Float,
        dither: Boolean = true,
    ) {
        val target = ensureStaging(command, width, height)
        dispatch(
            command, pq10Pipeline, sourceView, target.view, width, height, paperWhiteNits, if (dither) 1 else 0,
            dstStage = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, dstAccess = VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        MemoryStack.stackPush().use { stack ->
            val region = VkImageCopy.calloc(1, stack)
            region[0].srcSubresource().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1)
            region[0].dstSubresource().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1)
            region[0].extent().set(width, height, 1)
            VK10.vkCmdCopyImage(
                command,
                target.image,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                swapchainImage,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                region,
            )
        }
    }

    fun encodeToSwapchainView(
        command: VkCommandBuffer,
        sourceView: Long,
        swapchainView: Long,
        width: Int,
        height: Int,
        paperWhiteNits: Float,
        dither: Boolean = true,
    ) {
        dispatch(
            command, pq10Pipeline, sourceView, swapchainView, width, height, paperWhiteNits, if (dither) 1 else 0,
            dstStage = 0, dstAccess = 0,
        )
    }

    fun releaseStaging() {
        staging?.close()
        staging = null
        stagingWidth = 0
        stagingHeight = 0
    }

    private fun ensureStaging(command: VkCommandBuffer, width: Int, height: Int): GpuImage {
        val existing = staging
        if (existing != null && stagingWidth == width && stagingHeight == height) return existing
        releaseStaging()
        val created = GpuImage.create2D(
            device,
            width,
            height,
            HdrDisplay.HDR_SWAPCHAIN_FORMAT,
            VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        )
        command.transitionToGeneral(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            created.image,
        )
        staging = created
        stagingWidth = width
        stagingHeight = height
        return created
    }

    fun encodePq10(
        command: VkCommandBuffer,
        sourceView: Long,
        destinationView: Long,
        width: Int,
        height: Int,
        paperWhiteNits: Float,
        dither: Boolean,
    ) {
        dispatch(command, pq10Pipeline, sourceView, destinationView, width, height, paperWhiteNits, if (dither) 1 else 0)
    }

    fun encodeUiPq8(
        command: VkCommandBuffer,
        sourceView: Long,
        destinationView: Long,
        width: Int,
        height: Int,
        paperWhiteNits: Float,
    ) {
        dispatch(command, uiPq8Pipeline, sourceView, destinationView, width, height, paperWhiteNits, 0)
    }

    private fun dispatch(
        command: VkCommandBuffer,
        pipeline: ComputePipeline,
        sourceView: Long,
        destinationView: Long,
        width: Int,
        height: Int,
        paperWhiteNits: Float,
        ditherFlag: Int,
        dstStage: Int = VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        dstAccess: Int = VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
    ) {
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        pipeline.bind(command)
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout.handle, 2, null) { stack, writes ->
            writes.get().combinedImage(stack, 0, sourceView, linearSampler)
            writes.get().storageImage(stack, 1, destinationView)
        }
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                layout.handle,
                stack.malloc(PUSH_BYTES)
                    .putFloat(0, paperWhiteNits)
                    .putInt(4, ditherFlag),
            )
        }
        command.dispatchGroups((width + GROUP_SIZE - 1) / GROUP_SIZE, (height + GROUP_SIZE - 1) / GROUP_SIZE)
        if (dstStage != 0) {
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                dstStage,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                dstAccess,
            )
        }
    }

    override fun close() {
        releaseStaging()
        VK10.vkDestroySampler(device, linearSampler, null)
        uiPq8Pipeline.close()
        pq10Pipeline.close()
        layout.close()
    }

    private companion object {
        const val GROUP_SIZE = 8
        const val PUSH_BYTES = 2 * Int.SIZE_BYTES
    }
}

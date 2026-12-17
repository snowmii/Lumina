package me.snowmii.lumina.engine.exposure

import me.snowmii.dlss.api.ImageBinding
import me.snowmii.dlss.api.RayReconstructionDisplay
import me.snowmii.lumina.frame.HdrDisplay
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.imageBarriers
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.createPipelineLayout
import me.snowmii.lumina.vk.pipeline.createPushDescriptorSetLayout
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import me.snowmii.lumina.vk.pipeline.pushComputeInt
import me.snowmii.lumina.vk.pipeline.pushDescriptors
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkSamplerCreateInfo
import kotlin.math.min

/** Bloom, then tone mapping, on the display-resolution image RR hands back. */
internal class TonemapPass(private val context: VulkanContext) : RayReconstructionDisplay, AutoCloseable {
    private val device = context.requireVkDevice()
    private val descriptorLayout = context.createPushDescriptorSetLayout(
        VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1, 2),
        listOf(STORAGE_IMAGE, STORAGE_IMAGE, SAMPLED_IMAGE),
    )
    private val layout = context.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, PUSH_BYTES, descriptorLayout)
    private val pipeline = ComputePipeline(context, "assets/lumina/shaders/tonemap.spv", layout, VK10.VK_NULL_HANDLE)
    private val hdrPipeline = ComputePipeline(context, "assets/lumina/shaders/tonemap_hdr.spv", layout, VK10.VK_NULL_HANDLE)
    private val bloomDescriptorLayout = context.createPushDescriptorSetLayout(
        VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1, 2),
        listOf(STORAGE_IMAGE, SAMPLED_IMAGE, STORAGE_IMAGE),
    )
    private val bloomLayout =
        context.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, Int.SIZE_BYTES, bloomDescriptorLayout)
    private val bloomPipeline =
        ComputePipeline(context, "assets/lumina/shaders/bloom.spv", bloomLayout, VK10.VK_NULL_HANDLE)
    private val linearSampler = createLinearSampler()

    /** Level i is the display size halved i + 1 times, down to the coarsest level of at least 2 texels. */
    private var levels: List<GpuImage> = emptyList()
    private var levelsWidth = 0
    private var levelsHeight = 0

    override fun record(
        command: VkCommandBuffer, radiance: ImageBinding, output: ImageBinding, width: Int, height: Int,
    ) {
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        ensureLevels(command, width, height)
        val strength = LuminaConfig.bloom.toFloat()
        if (strength > 0f) recordBloom(command, radiance)
        val hdrOutput = output.format() == VK10.VK_FORMAT_R16G16B16A16_SFLOAT
        (if (hdrOutput) hdrPipeline else pipeline).bind(command)
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 3, null) { stack, writes ->
            writes.get().storageImage(stack, 0, radiance.view())
            writes.get().storageImage(stack, 1, output.view())
            writes.get().combinedImage(stack, 2, levels[0].view, linearSampler)
        }
        val headroom = if (hdrOutput) HdrDisplay.headroomRatio() else 1f
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                layout,
                stack.malloc(PUSH_BYTES).putFloat(0, LuminaExposure.currentExposure)
                    .putInt(4, LuminaConfig.tonemapOperator.ordinal)
                    .putFloat(8, strength)
                    .putInt(12, levels.size)
                    .putFloat(16, headroom),
            )
        }
        command.dispatchGroups(groups(width), groups(height))
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
        )
    }

    /** Down the pyramid, then back up adding each coarser level in; level 0 ends up holding the sum of all of them. */
    private fun recordBloom(command: VkCommandBuffer, radiance: ImageBinding) {
        bloomPipeline.bind(command)
        bloomStep(command, radiance, MODE_FIRST_DOWN, source = 0, target = 0)
        for (level in 1..<levels.size) bloomStep(command, radiance, MODE_DOWN, level - 1, level)
        for (level in levels.size - 2 downTo 0) bloomStep(command, radiance, MODE_UP, level + 1, level)
    }

    private fun bloomStep(command: VkCommandBuffer, radiance: ImageBinding, mode: Int, source: Int, target: Int) {
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, bloomLayout, 3, null) { stack, writes ->
            writes.get().storageImage(stack, 0, radiance.view())
            writes.get().combinedImage(stack, 1, levels[source].view, linearSampler)
            writes.get().storageImage(stack, 2, levels[target].view)
        }
        command.pushComputeInt(bloomLayout, mode)
        command.dispatchGroups(groups(levelSize(levelsWidth, target)), groups(levelSize(levelsHeight, target)))
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    private fun ensureLevels(command: VkCommandBuffer, width: Int, height: Int) {
        if (width == levelsWidth && height == levelsHeight) return
        retireLevels()
        val count = (min(width, height).takeHighestOneBit().countTrailingZeroBits() - 1).coerceAtLeast(1)
        levels = List(count) { level ->
            GpuImage.create2D(
                device, levelSize(width, level), levelSize(height, level), VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                requiredMemory = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            )
        }
        levelsWidth = width
        levelsHeight = height
        command.imageBarriers(
            VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            levels.map {
                ImageTransition(
                    it.image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                )
            },
        )
    }

    private fun retireLevels() {
        val retired = levels
        levels = emptyList()
        levelsWidth = 0
        levelsHeight = 0
        if (retired.isNotEmpty()) context.retire(context.lastSubmittedToken()) { retired.forEach(GpuImage::close) }
    }

    private fun createLinearSampler(): Long = MemoryStack.stackPush().use { stack ->
        val createInfo = VkSamplerCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
            .magFilter(VK10.VK_FILTER_LINEAR)
            .minFilter(VK10.VK_FILTER_LINEAR)
            .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
            .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateSampler(device, createInfo, null, handle), "vkCreateSampler")
        handle[0]
    }

    override fun close() {
        levels.forEach(GpuImage::close)
        levels = emptyList()
        VK10.vkDestroySampler(device, linearSampler, null)
        bloomPipeline.close()
        VK10.vkDestroyPipelineLayout(device, bloomLayout, null)
        VK10.vkDestroyDescriptorSetLayout(device, bloomDescriptorLayout, null)
        hdrPipeline.close()
        pipeline.close()
        VK10.vkDestroyPipelineLayout(device, layout, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
    }

    private companion object {
        const val GROUP_SIZE = 8
        const val STORAGE_IMAGE = VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
        const val SAMPLED_IMAGE = VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        const val PUSH_BYTES = 5 * Int.SIZE_BYTES
        const val MODE_FIRST_DOWN = 0
        const val MODE_DOWN = 1
        const val MODE_UP = 2

        fun groups(size: Int) = (size + GROUP_SIZE - 1) / GROUP_SIZE
        fun levelSize(size: Int, level: Int) = (size shr (level + 1)).coerceAtLeast(1)
    }
}

package me.snowmii.lumina.display

import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.commands.clearColorImage
import me.snowmii.lumina.vk.commands.imageBarriers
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
import kotlin.math.min

class PostProcessPass(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val tonemapLayout = PushComputeLayout(
        context, listOf(0, 1, 2), listOf(STORAGE_IMAGE, STORAGE_IMAGE, SAMPLED_IMAGE), TONEMAP_PUSH_BYTES,
    )
    private val linearPipeline = ComputePipeline(
        context, "assets/lumina/shaders/tonemap_hdr.spv", tonemapLayout.handle, VK10.VK_NULL_HANDLE,
    )
    private val sdrPipeline = ComputePipeline(
        context, "assets/lumina/shaders/tonemap.spv", tonemapLayout.handle, VK10.VK_NULL_HANDLE,
    )
    private val bloomLayout = PushComputeLayout(
        context, listOf(0, 1, 2), listOf(STORAGE_IMAGE, SAMPLED_IMAGE, STORAGE_IMAGE), BLOOM_PUSH_BYTES,
    )
    private val bloomPipeline = ComputePipeline(
        context, "assets/lumina/shaders/bloom.spv", bloomLayout.handle, VK10.VK_NULL_HANDLE,
    )
    private val linearSampler = context.createSampler(VK10.VK_FILTER_LINEAR)
    private val dummyBloom = GpuImage.create2D(
        device, 1, 1, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        requiredMemory = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
    )
    private val worldLinearTarget = ResizableImage(
        context,
        defaultFormat = VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        usage = VK10.VK_IMAGE_USAGE_STORAGE_BIT or
            VK10.VK_IMAGE_USAGE_SAMPLED_BIT or
            VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
    )

    private var dummyInitialized = false
    private var levels: List<GpuImage> = emptyList()
    private var levelsWidth = 0
    private var levelsHeight = 0

    val worldLinear: ImageBinding?
        get() = worldLinearTarget.binding
    val worldLinearWidth: Int
        get() = worldLinearTarget.width
    val worldLinearHeight: Int
        get() = worldLinearTarget.height

    fun recordToLinear(
        command: VkCommandBuffer,
        radiance: ImageBinding,
        width: Int,
        height: Int,
        exposure: Float,
        headroom: Float,
        tonemapOperator: Int,
        bloomStrength: Float,
    ): ImageBinding {
        val target = worldLinearTarget.ensure(command, width, height)
        record(
            command = command,
            radianceView = radiance.view,
            outputView = target.view,
            width = width,
            height = height,
            exposure = exposure,
            headroom = headroom.coerceAtLeast(1f),
            tonemapOperator = tonemapOperator,
            bloomStrength = bloomStrength,
            linearOutput = true,
        )
        return checkNotNull(worldLinearTarget.binding)
    }

    fun recordToSdr(
        command: VkCommandBuffer,
        radiance: ImageBinding,
        output: ImageBinding,
        width: Int,
        height: Int,
        exposure: Float,
        tonemapOperator: Int,
        bloomStrength: Float,
    ) {
        record(
            command = command,
            radianceView = radiance.view,
            outputView = output.view,
            width = width,
            height = height,
            exposure = exposure,
            headroom = 1f,
            tonemapOperator = tonemapOperator,
            bloomStrength = bloomStrength,
            linearOutput = false,
        )
    }

    private fun record(
        command: VkCommandBuffer,
        radianceView: Long,
        outputView: Long,
        width: Int,
        height: Int,
        exposure: Float,
        headroom: Float,
        tonemapOperator: Int,
        bloomStrength: Float,
        linearOutput: Boolean,
    ) {
        ensureDummyBloom(command)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        val clampedBloom = bloomStrength.coerceAtLeast(0f)
        val bloomView: Long
        val bloomLevelCount: Int
        if (clampedBloom > 0f) {
            ensureLevels(command, width, height)
            recordBloom(command, radianceView, exposure)
            bloomView = levels[0].view
            bloomLevelCount = levels.size
        } else {
            retireLevels()
            bloomView = dummyBloom.view
            bloomLevelCount = 1
        }
        (if (linearOutput) linearPipeline else sdrPipeline).bind(command)
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, tonemapLayout.handle, 3, null) { stack, writes ->
            writes.get().storageImage(stack, 0, radianceView)
            writes.get().storageImage(stack, 1, outputView)
            writes.get().combinedImage(stack, 2, bloomView, linearSampler)
        }
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                tonemapLayout.handle,
                stack.malloc(TONEMAP_PUSH_BYTES)
                    .putFloat(0, exposure)
                    .putInt(4, tonemapOperator)
                    .putFloat(8, clampedBloom)
                    .putInt(12, bloomLevelCount)
                    .putFloat(16, headroom),
            )
        }
        command.dispatchGroups(groups(width), groups(height))
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or
                VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or
                VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT or
                VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT or
                VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
    }

    private fun recordBloom(command: VkCommandBuffer, radianceView: Long, exposure: Float) {
        bloomPipeline.bind(command)
        bloomStep(command, radianceView, dummyBloom.view, target = 0, mode = MODE_FIRST_DOWN, exposure = exposure)
        for (level in 1..<levels.size) {
            bloomStep(command, radianceView, levels[level - 1].view, target = level, mode = MODE_DOWN, exposure = exposure)
        }
        for (level in levels.size - 2 downTo 0) {
            bloomStep(command, radianceView, levels[level + 1].view, target = level, mode = MODE_UP, exposure = exposure)
        }
    }

    private fun bloomStep(
        command: VkCommandBuffer,
        radianceView: Long,
        sourceView: Long,
        target: Int,
        mode: Int,
        exposure: Float,
    ) {
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, bloomLayout.handle, 3, null) { stack, writes ->
            writes.get().storageImage(stack, 0, radianceView)
            writes.get().combinedImage(stack, 1, sourceView, linearSampler)
            writes.get().storageImage(stack, 2, levels[target].view)
        }
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                bloomLayout.handle,
                stack.malloc(BLOOM_PUSH_BYTES).putInt(0, mode).putFloat(4, exposure),
            )
        }
        command.dispatchGroups(groups(levelSize(levelsWidth, target)), groups(levelSize(levelsHeight, target)))
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    private fun ensureDummyBloom(command: VkCommandBuffer) {
        if (dummyInitialized) return
        command.transitionToGeneral(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, dummyBloom.image,
        )
        command.clearColorImage(dummyBloom.image, 0f)
        command.imageBarriers(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            listOf(
                ImageTransition(
                    dummyBloom.image, VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
                ),
            ),
        )
        dummyInitialized = true
    }

    private fun ensureLevels(command: VkCommandBuffer, width: Int, height: Int) {
        if (levels.isNotEmpty() && width == levelsWidth && height == levelsHeight) return
        val count = (min(width, height).takeHighestOneBit().countTrailingZeroBits() - 1).coerceAtLeast(1)
        val created = ArrayList<GpuImage>(count)
        try {
            for (level in 0..<count) {
                created += GpuImage.create2D(
                    device, levelSize(width, level), levelSize(height, level), VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                    requiredMemory = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                )
            }
        } catch (failure: Throwable) {
            created.forEach(GpuImage::close)
            throw failure
        }
        retireLevels()
        levels = created
        levelsWidth = width
        levelsHeight = height
        command.transitionToGeneral(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            *LongArray(levels.size) { levels[it].image },
        )
    }

    private fun retireLevels() {
        val retired = levels
        if (retired.isEmpty()) return
        levels = emptyList()
        levelsWidth = 0
        levelsHeight = 0
        context.retire(context.lastSubmittedToken()) { retired.forEach(GpuImage::close) }
    }

    override fun close() {
        levels.forEach(GpuImage::close)
        levels = emptyList()
        levelsWidth = 0
        levelsHeight = 0
        worldLinearTarget.close()
        dummyBloom.close()
        VK10.vkDestroySampler(device, linearSampler, null)
        bloomPipeline.close()
        bloomLayout.close()
        linearPipeline.close()
        sdrPipeline.close()
        tonemapLayout.close()
    }

    private companion object {
        const val GROUP_SIZE = 8
        const val STORAGE_IMAGE = VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
        const val SAMPLED_IMAGE = VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        const val TONEMAP_PUSH_BYTES = 5 * Int.SIZE_BYTES
        const val BLOOM_PUSH_BYTES = 2 * Int.SIZE_BYTES
        const val MODE_FIRST_DOWN = 0
        const val MODE_DOWN = 1
        const val MODE_UP = 2

        fun groups(size: Int) = (size + GROUP_SIZE - 1) / GROUP_SIZE
        fun levelSize(size: Int, level: Int) = (size shr (level + 1)).coerceAtLeast(1)
    }
}

package me.snowmii.lumina.display

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.commands.clearColorImage
import me.snowmii.lumina.vk.commands.copyImage
import me.snowmii.lumina.vk.commands.imageBarriers
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushLayout
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.createSampler
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import kotlin.math.min

class PostProcessPass(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    private val tonemapLayout = PushLayout(
        context, VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1, 2),
        listOf(STORAGE_IMAGE, STORAGE_IMAGE, SAMPLED_IMAGE), TONEMAP_PUSH_BYTES,
    )
    private val linearPipeline =
        ComputePipeline(context, "assets/lumina/shaders/tonemap_hdr.spv", tonemapLayout.handle, VK10.VK_NULL_HANDLE)
    private val sdrPipeline =
        ComputePipeline(context, "assets/lumina/shaders/tonemap.spv", tonemapLayout.handle, VK10.VK_NULL_HANDLE)
    private val bloomLayout = PushLayout(
        context, VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1, 2),
        listOf(STORAGE_IMAGE, SAMPLED_IMAGE, STORAGE_IMAGE), BLOOM_PUSH_BYTES,
    )
    private val bloomPipeline =
        ComputePipeline(context, "assets/lumina/shaders/bloom.spv", bloomLayout.handle, VK10.VK_NULL_HANDLE)
            .also { it.compile(MODE_DOWN); it.compile(MODE_UP) }
    private val linearSampler = context.createSampler(VK10.VK_FILTER_LINEAR)
    private val dummyBloom = GpuImage.create2D(
        device, 1, 1, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
    )
    private val worldLinearTarget = ResizableImage(
        context, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
    )
    private val sdrTarget = ResizableImage(
        context, VK10.VK_FORMAT_R8G8B8A8_UNORM,
        VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
    )
    private var dummyInitialized = false
    private var levels: List<GpuImage> = emptyList()
    private var levelsWidth = 0
    private var levelsHeight = 0

    val worldLinear: ImageBinding? get() = worldLinearTarget.binding

    fun recordToLinear(
        command: VkCommandBuffer, radiance: ImageBinding, width: Int, height: Int,
        exposure: Float, operatorOrdinal: Int, bloomStrength: Float, headroom: Float,
    ): ImageBinding {
        val target = worldLinearTarget.ensure(command, width, height)
        record(
            command,
            linearPipeline,
            radiance.view,
            target.view,
            width,
            height,
            exposure,
            operatorOrdinal,
            bloomStrength,
            headroom,
        )
        return checkNotNull(worldLinearTarget.binding)
    }

    fun recordToSdr(
        command: VkCommandBuffer, radiance: ImageBinding, destination: ImageBinding, width: Int, height: Int,
        exposure: Float, operatorOrdinal: Int, bloomStrength: Float,
    ) {
        val target = sdrTarget.ensure(command, width, height)
        record(
            command, sdrPipeline, radiance.view, target.view, width, height, exposure, operatorOrdinal, bloomStrength, 1f,
            trailingBarrier = false,
        )
        command.imageBarriers(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            listOf(
                ImageTransition(
                    target.image,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT,
                ),
                ImageTransition(
                    destination.image,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    0,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                ),
            ),
        )
        command.copyImage(
            target.image,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            destination.image,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            width,
            height,
        )
        command.imageBarriers(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            listOf(
                ImageTransition(
                    target.image,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT,
                ),
                ImageTransition(
                    destination.image,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
                ),
            ),
        )
    }

    fun retireSdrTarget() = sdrTarget.retire()

    private fun record(
        command: VkCommandBuffer, pipeline: ComputePipeline, radianceView: Long, destinationView: Long,
        width: Int, height: Int, exposure: Float, operatorOrdinal: Int, bloomStrength: Float, headroom: Float,
        trailingBarrier: Boolean = true,
    ) {
        val clampedBloom = bloomStrength.coerceAtLeast(0f)
        val bloomView: Long
        val bloomLevelCount: Int
        if (clampedBloom > 0f) {
            ensureLevels(command, width, height)
            recordBloom(command, radianceView, exposure)
            bloomView = levels.first().view
            bloomLevelCount = levels.size
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
        } else {
            ensureDummyBloom(command)
            bloomView = dummyBloom.view
            bloomLevelCount = 1
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
        }
        pipeline.bind(command)
        tonemapLayout.pushDescriptors(command, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, 3) { stack, writes ->
            writes.get().storageImage(stack, 0, radianceView)
            writes.get().storageImage(stack, 1, destinationView)
            writes.get().combinedImage(stack, 2, bloomView, linearSampler)
        }
        MemoryStack.stackPush().use { stack ->
            val data = stack.malloc(TONEMAP_PUSH_BYTES)
                .putFloat(exposure).putInt(operatorOrdinal).putFloat(clampedBloom)
                .putInt(bloomLevelCount).putFloat(headroom.coerceAtLeast(1f)).flip()
            tonemapLayout.pushConstants(command, data)
        }
        VK10.vkCmdDispatch(command, groups(width), groups(height), 1)
        if (trailingBarrier) {
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT,
            )
        }
    }

    private fun recordBloom(command: VkCommandBuffer, radianceView: Long, exposure: Float) {
        ensureDummyBloom(command)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        for (i in levels.indices) {
            if (i > 0) command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
            if (i == 0) bloomPipeline.bind(command, MODE_FIRST_DOWN)
            else if (i == 1) bloomPipeline.bind(command, MODE_DOWN)
            val src = if (i == 0) dummyBloom.view else levels[i - 1].view
            bloomStep(
                command,
                radianceView,
                src,
                levels[i].view,
                levelSize(levelsWidth, i),
                levelSize(levelsHeight, i),
                exposure,
            )
        }
        bloomPipeline.bind(command, MODE_UP)
        for (i in levels.lastIndex - 1 downTo 0) {
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
            bloomStep(
                command,
                radianceView,
                levels[i + 1].view,
                levels[i].view,
                levelSize(levelsWidth, i),
                levelSize(levelsHeight, i),
                exposure,
            )
        }
    }

    private fun bloomStep(
        command: VkCommandBuffer, radianceView: Long, sourceView: Long, targetView: Long,
        width: Int, height: Int, exposure: Float,
    ) {
        bloomLayout.pushDescriptors(command, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, 3) { stack, writes ->
            writes.get().storageImage(stack, 0, radianceView)
            writes.get().combinedImage(stack, 1, sourceView, linearSampler)
            writes.get().storageImage(stack, 2, targetView)
        }
        MemoryStack.stackPush().use { stack ->
            bloomLayout.pushConstants(command, stack.malloc(BLOOM_PUSH_BYTES).putFloat(exposure).flip())
        }
        VK10.vkCmdDispatch(command, groups(width), groups(height), 1)
    }

    private fun ensureDummyBloom(command: VkCommandBuffer) {
        if (dummyInitialized) return
        command.transitionToGeneral(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, dummyBloom.image)
        command.clearColorImage(dummyBloom.image, 0f)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
        )
        dummyInitialized = true
    }

    private fun ensureLevels(command: VkCommandBuffer, width: Int, height: Int) {
        if (levels.isNotEmpty() && levelsWidth == width && levelsHeight == height) return
        val count = (min(width, height).takeHighestOneBit().countTrailingZeroBits() - 1).coerceAtLeast(1)
        val created = ArrayList<GpuImage>(count)
        try {
            for (i in 0..<count) created += GpuImage.create2D(
                device, levelSize(width, i), levelSize(height, i), VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
            )
        } catch (t: Throwable) {
            created.forEach(GpuImage::close); throw t
        }
        retireLevels()
        levels = created; levelsWidth = width; levelsHeight = height
        command.transitionToGeneral(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            *LongArray(created.size) { created[it].image },
        )
    }

    private fun retireLevels() {
        val retired = levels
        levels = emptyList(); levelsWidth = 0; levelsHeight = 0
        if (retired.isNotEmpty()) context.retire(context.lastSubmittedToken()) { retired.forEach(GpuImage::close) }
    }

    override fun close() {
        sdrTarget.close()
        worldLinearTarget.close()
        levels.forEach(GpuImage::close); levels = emptyList()
        dummyBloom.close()
        VK10.vkDestroySampler(device, linearSampler, null)
        bloomPipeline.close(); bloomLayout.close()
        sdrPipeline.close(); linearPipeline.close(); tonemapLayout.close()
    }

    private companion object {
        const val GROUP_SIZE = 8
        const val STORAGE_IMAGE = VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
        const val SAMPLED_IMAGE = VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        const val TONEMAP_PUSH_BYTES = 5 * Int.SIZE_BYTES
        const val BLOOM_PUSH_BYTES = Int.SIZE_BYTES
        const val MODE_FIRST_DOWN = 0
        const val MODE_DOWN = 1
        const val MODE_UP = 2
        fun groups(size: Int) = (size + GROUP_SIZE - 1) / GROUP_SIZE
        fun levelSize(size: Int, level: Int) = (size shr (level + 1)).coerceAtLeast(1)
    }
}

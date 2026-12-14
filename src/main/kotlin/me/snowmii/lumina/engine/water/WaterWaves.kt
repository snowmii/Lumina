package me.snowmii.lumina.engine.water

import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.createImageView
import me.snowmii.lumina.vk.commands.imageBarriers
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.createPipelineLayout
import me.snowmii.lumina.vk.pipeline.createPushDescriptorSetLayout
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import me.snowmii.lumina.vk.pipeline.pushDescriptors
import me.snowmii.lumina.vk.pipeline.storageBuffer
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkSamplerCreateInfo

/** Each frame, turns [WaveSpectrum]'s modes into one mipmapped slope tile per cascade. */
internal class WaterWaves(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val grid = WaveSpectrum.GRID
    private val cascades = WaveSpectrum.cascades
    private val mipLevels = Integer.numberOfTrailingZeros(grid) + 1
    private val modes: DeviceBuffer
    private val rows = DeviceBuffer.createDeviceLocal(
        device, grid.toLong() * grid * cascades * COMPLEX_BYTES, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
    )
    private val slopes = GpuImage.create2D(
        device, grid, grid, FORMAT, VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
        VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, mipLevels, cascades,
    )
    private val levelViews = List(mipLevels) { createImageView(device, slopes.image, FORMAT, it, 1, cascades) }
    private val sampler = createRepeatingSampler()
    private val descriptorLayout = context.createPushDescriptorSetLayout(
        VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1, 2, 3),
        listOf(STORAGE_BUFFER, STORAGE_BUFFER, STORAGE_IMAGE, STORAGE_IMAGE),
    )
    private val layout = context.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, PUSH_BYTES, descriptorLayout)
    private val pipeline = ComputePipeline(context, "assets/lumina/shaders/water_waves.spv", layout, VK10.VK_NULL_HANDLE)

    val texture = ImageBinding(slopes.view, slopes.image, FORMAT, sampler)

    init {
        val data = WaveSpectrum.modes()
        val bytes = data.remaining().toLong()
        modes = DeviceBuffer.createDeviceLocal(device, bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
        val staging = DeviceBuffer.createStaging(device, bytes).also { it.write(data) }
        val command = context.allocateRecordingCommandBuffer()
        command.copyBuffer(staging.handle(), modes.handle(), bytes)
        command.imageBarriers(
            VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or context.shaderStages,
            listOf(
                ImageTransition(
                    slopes.image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                ),
            ),
        )
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
        )
        context.retire(context.enqueueOnEngineEncoder(command)) { staging.close() }
    }

    /** [waveTicks] is ticks into the game day; the slopes repeat exactly when it wraps. */
    fun record(command: VkCommandBuffer, waveTicks: Float) {
        val wholeTicks = waveTicks.toInt()
        pipeline.bind(command)
        step(command, waveTicks, wholeTicks, MODE_ROWS, 0, grid, cascades)
        step(command, waveTicks, wholeTicks, MODE_COLUMNS, 0, grid, cascades)
        for (level in 1..<mipLevels) {
            val texels = (grid shr level) * (grid shr level)
            step(command, waveTicks, wholeTicks, MODE_MIP, level, (texels + GROUP_SIZE - 1) / GROUP_SIZE, cascades)
        }
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, context.shaderStages,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
        )
    }

    private fun step(
        command: VkCommandBuffer, waveTicks: Float, wholeTicks: Int, mode: Int, level: Int, groupsX: Int, groupsY: Int,
    ) {
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 4, null) { stack, writes ->
            writes.get().storageBuffer(stack, 0, modes.handle(), 0L, modes.size())
            writes.get().storageBuffer(stack, 1, rows.handle(), 0L, rows.size())
            writes.get().storageImage(stack, 2, levelViews[maxOf(level - 1, 0)])
            writes.get().storageImage(stack, 3, levelViews[level])
        }
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                layout,
                stack.malloc(PUSH_BYTES).putInt(0, mode).putInt(4, wholeTicks).putFloat(8, waveTicks - wholeTicks),
            )
        }
        command.dispatchGroups(groupsX, groupsY)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    private fun createRepeatingSampler(): Long = MemoryStack.stackPush().use { stack ->
        val createInfo = VkSamplerCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
            .magFilter(VK10.VK_FILTER_LINEAR)
            .minFilter(VK10.VK_FILTER_LINEAR)
            .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
            .maxLod(VK10.VK_LOD_CLAMP_NONE)
            .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
            .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
            .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateSampler(device, createInfo, null, handle), "vkCreateSampler")
        handle[0]
    }

    override fun close() {
        pipeline.close()
        VK10.vkDestroyPipelineLayout(device, layout, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
        VK10.vkDestroySampler(device, sampler, null)
        levelViews.forEach { VK10.vkDestroyImageView(device, it, null) }
        slopes.close()
        rows.close()
        modes.close()
    }

    private companion object {
        const val FORMAT = VK10.VK_FORMAT_R16G16_SFLOAT
        const val COMPLEX_BYTES = 2 * Float.SIZE_BYTES
        const val GROUP_SIZE = 128
        const val PUSH_BYTES = 3 * Int.SIZE_BYTES
        const val STORAGE_BUFFER = VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
        const val STORAGE_IMAGE = VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
        const val MODE_ROWS = 0
        const val MODE_COLUMNS = 1
        const val MODE_MIP = 2
    }
}

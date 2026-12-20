package me.snowmii.lumina.engine.water

import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.createImageView
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushComputeLayout
import me.snowmii.lumina.vk.pipeline.createSampler
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import me.snowmii.lumina.vk.pipeline.pushDescriptors
import me.snowmii.lumina.vk.pipeline.storageBuffer
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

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
    private val sampler = context.createSampler(
        VK10.VK_FILTER_LINEAR,
        mipmapMode = VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR,
        addressMode = VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT,
        maxLod = VK10.VK_LOD_CLAMP_NONE,
    )
    private val layout = PushComputeLayout(
        context, listOf(0, 1, 2, 3, 4, 5),
        listOf(STORAGE_BUFFER, STORAGE_BUFFER, STORAGE_IMAGE, STORAGE_IMAGE, STORAGE_IMAGE, STORAGE_IMAGE),
        PUSH_BYTES,
    )
    private val pipeline = ComputePipeline(context, "assets/lumina/shaders/water_waves.spv", layout.handle, VK10.VK_NULL_HANDLE)
    private var lastWaveTicks = Float.NaN

    val texture = ImageBinding(slopes.view, slopes.image, FORMAT, sampler)

    init {
        val data = WaveSpectrum.modes()
        val bytes = data.remaining().toLong()
        modes = DeviceBuffer.createDeviceLocal(device, bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false)
        val staging = DeviceBuffer.createStaging(device, bytes).also { it.write(data) }
        val command = context.allocateRecordingCommandBuffer()
        command.copyBuffer(staging.handle(), modes.handle(), bytes)
        command.transitionToGeneral(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or context.shaderStages,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            slopes.image,
        )
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
        )
        context.retire(context.enqueueOnEngineEncoder(command)) { staging.close() }
    }

    /** [waveTicks] is ticks into the game day; the slopes repeat exactly when it wraps. */
    fun record(command: VkCommandBuffer, waveTicks: Float) {
        if (waveTicks == lastWaveTicks) return
        lastWaveTicks = waveTicks
        val wholeTicks = waveTicks.toInt()
        pipeline.bind(command)
        step(command, waveTicks, wholeTicks, MODE_ROWS, 0, 1, grid, cascades, 1, finalStep = false)
        step(command, waveTicks, wholeTicks, MODE_COLUMNS, 0, 1, grid, cascades, 1, finalStep = mipLevels <= 1)
        var source = 0
        while (source < mipLevels - 1) {
            val count = minOf(3, mipLevels - 1 - source)
            val firstSize = grid shr (source + 1)
            val groupsXY = (firstSize + 7) / 8
            val nextSource = source + count
            step(
                command, waveTicks, wholeTicks, MODE_MIP_3, source, count,
                groupsXY, groupsXY, cascades, finalStep = nextSource >= mipLevels - 1,
            )
            source = nextSource
        }
    }

    private fun step(
        command: VkCommandBuffer, waveTicks: Float, wholeTicks: Int, mode: Int, sourceLevel: Int, count: Int,
        groupsX: Int, groupsY: Int, groupsZ: Int, finalStep: Boolean,
    ) {
        val out0 = if (mode == MODE_MIP_3) levelViews[sourceLevel + 1] else levelViews[0]
        val out1 = levelViews[minOf(sourceLevel + 2, mipLevels - 1)]
        val out2 = levelViews[minOf(sourceLevel + 3, mipLevels - 1)]
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout.handle, 6, null) { stack, writes ->
            writes.get().storageBuffer(stack, 0, modes.handle(), 0L, modes.size())
            writes.get().storageBuffer(stack, 1, rows.handle(), 0L, rows.size())
            writes.get().storageImage(stack, 2, levelViews[sourceLevel])
            writes.get().storageImage(stack, 3, out0)
            writes.get().storageImage(stack, 4, out1)
            writes.get().storageImage(stack, 5, out2)
        }
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                layout.handle,
                stack.malloc(PUSH_BYTES)
                    .putInt(0, mode)
                    .putInt(4, wholeTicks)
                    .putFloat(8, waveTicks - wholeTicks)
                    .putInt(12, count),
            )
        }
        command.dispatchGroups(groupsX, groupsY, groupsZ)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            if (finalStep) context.shaderStages else VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            if (finalStep) VK10.VK_ACCESS_SHADER_READ_BIT else VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    override fun close() {
        pipeline.close()
        layout.close()
        VK10.vkDestroySampler(device, sampler, null)
        levelViews.forEach { VK10.vkDestroyImageView(device, it, null) }
        slopes.close()
        rows.close()
        modes.close()
    }

    private companion object {
        const val FORMAT = VK10.VK_FORMAT_R16G16_SFLOAT
        const val COMPLEX_BYTES = 2 * Float.SIZE_BYTES
        const val PUSH_BYTES = 4 * Int.SIZE_BYTES
        const val STORAGE_BUFFER = VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
        const val STORAGE_IMAGE = VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
        const val MODE_ROWS = 0
        const val MODE_COLUMNS = 1
        const val MODE_MIP_3 = 2
    }
}

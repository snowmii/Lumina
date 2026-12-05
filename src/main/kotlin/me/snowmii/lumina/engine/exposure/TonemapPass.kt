package me.snowmii.lumina.engine.exposure

import me.snowmii.dlss.api.ImageBinding
import me.snowmii.dlss.api.RayReconstructionDisplay
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.createPipelineLayout
import me.snowmii.lumina.vk.pipeline.createPushDescriptorSetLayout
import me.snowmii.lumina.vk.pipeline.dispatchGroups
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import me.snowmii.lumina.vk.pipeline.pushDescriptors
import me.snowmii.lumina.vk.pipeline.storageImage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

internal class TonemapPass(context: VulkanContext) : RayReconstructionDisplay, AutoCloseable {
    private val device = context.requireVkDevice()
    private val descriptorLayout = context.createPushDescriptorSetLayout(
        VK10.VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1),
        listOf(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
    )
    private val layout = context.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, PUSH_BYTES, descriptorLayout)
    private val pipeline = ComputePipeline(context, "assets/lumina/shaders/tonemap.spv", layout, VK10.VK_NULL_HANDLE)

    override fun record(command: VkCommandBuffer, radiance: ImageBinding, output: ImageBinding, width: Int, height: Int) {
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        pipeline.bind(command)
        command.pushDescriptors(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, layout, 2, null) { stack, writes ->
            writes.get().storageImage(stack, 0, radiance.view())
            writes.get().storageImage(stack, 1, output.view())
        }
        MemoryStack.stackPush().use { stack ->
            command.pushComputeConstants(
                layout,
                stack.malloc(PUSH_BYTES).putFloat(0, LuminaExposure.currentExposure)
                    .putInt(Float.SIZE_BYTES, LuminaConfig.tonemapOperator.ordinal),
            )
        }
        command.dispatchGroups((width + GROUP_SIZE - 1) / GROUP_SIZE, (height + GROUP_SIZE - 1) / GROUP_SIZE)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT,
        )
    }

    override fun close() {
        pipeline.close()
        VK10.vkDestroyPipelineLayout(device, layout, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
    }

    private companion object {
        const val GROUP_SIZE = 8
        const val PUSH_BYTES = Float.SIZE_BYTES + Int.SIZE_BYTES
    }
}

package me.snowmii.lumina.engine.accel.anchor

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDependencyInfo
import org.lwjgl.vulkan.VkMemoryBarrier2
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkShaderModuleCreateInfo

/** Shifts a completed FIF slot in place; the owner never records into an in-flight slot. */
internal class InstanceAnchorShift(context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private var layout = 0L
    private var pipeline = 0L

    init {
        val resource = "assets/lumina/shaders/cs_shift_instances.spv"
        val bytes = requireNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "Missing $resource" }
            .use { it.readAllBytes() }
        val code = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        try {
            MemoryStack.stackPush().use { stack ->
                val handle = stack.mallocLong(1)
                val moduleInfo = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO).pCode(code)
                VulkanMemory.checkVk(VK10.vkCreateShaderModule(device, moduleInfo, null, handle), "anchor shift shader")
                val module = handle[0]
                try {
                    val range = VkPushConstantRange.calloc(1, stack)
                    range[0].stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES)
                    val layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO).pPushConstantRanges(range)
                    VulkanMemory.checkVk(VK10.vkCreatePipelineLayout(device, layoutInfo, null, handle), "anchor shift layout")
                    layout = handle[0]
                    val info = VkComputePipelineCreateInfo.calloc(1, stack)
                    info[0].sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO).layout(layout)
                    info[0].stage().sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"))
                    VulkanMemory.checkVk(VK10.vkCreateComputePipelines(device, 0L, info, null, handle), "anchor shift pipeline")
                    pipeline = handle[0]
                } finally {
                    VK10.vkDestroyShaderModule(device, module, null)
                }
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        } finally {
            MemoryUtil.memFree(code)
        }
    }

    fun record(
        command: VkCommandBuffer,
        instanceAddress: Long,
        instanceCount: Int,
        deltaX: Float,
        deltaY: Float,
        deltaZ: Float,
    ) {
        require(instanceAddress != 0L && instanceAddress % 8L == 0L)
        require(instanceCount >= 0)
        if (instanceCount == 0) return
        MemoryStack.stackPush().use { stack ->
            // Previous transfers must be visible to the read/modify/write shift. An old TLAS
            // build may have read the same descriptor data; complete it before overwriting.
            barrier(stack, command,
                VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK13.VK_ACCESS_2_MEMORY_READ_BIT or VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_READ_BIT or VK13.VK_ACCESS_2_SHADER_WRITE_BIT)
            val push = stack.malloc(PUSH_BYTES)
                .putLong(instanceAddress).putFloat(deltaX).putFloat(deltaY).putFloat(deltaZ).putInt(instanceCount).flip()
            VK10.vkCmdBindPipeline(command, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
            VK10.vkCmdPushConstants(command, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push)
            VK10.vkCmdDispatch(command, (instanceCount + 63) / 64, 1, 1)
            // Catch-up uploads may overwrite dirty descriptors after this dispatch. The TLAS
            // consumes the remainder directly; both uses must wait for the compute writes.
            barrier(stack, command,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_READ_BIT or VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR.toLong() or
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                VK13.VK_ACCESS_2_SHADER_READ_BIT or VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
        }
    }

    private fun barrier(
        stack: MemoryStack,
        command: VkCommandBuffer,
        sourceStages: Long,
        sourceAccess: Long,
        destinationStages: Long,
        destinationAccess: Long,
    ) {
        val memory = VkMemoryBarrier2.calloc(1, stack)
        memory[0].sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
            .srcStageMask(sourceStages).srcAccessMask(sourceAccess)
            .dstStageMask(destinationStages).dstAccessMask(destinationAccess)
        val dependency = VkDependencyInfo.calloc(stack)
            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO).pMemoryBarriers(memory)
        if (device.capabilities.vkCmdPipelineBarrier2 != 0L) VK13.vkCmdPipelineBarrier2(command, dependency)
        else KHRSynchronization2.vkCmdPipelineBarrier2KHR(command, dependency)
    }

    /** SceneAcceleration waits for device idle before destroying this pipeline. */
    override fun close() {
        if (pipeline != 0L) VK10.vkDestroyPipeline(device, pipeline, null)
        if (layout != 0L) VK10.vkDestroyPipelineLayout(device, layout, null)
        pipeline = 0L
        layout = 0L
    }

    private companion object {
        const val PUSH_BYTES = 24
    }
}

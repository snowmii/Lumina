package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkWriteDescriptorSet
import java.nio.ByteBuffer

internal class ComputeBindings(
    context: VulkanContext, bindings: List<Int>, types: List<Int>, textureLayout: Long?,
) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val descriptorLayout = context.createPushDescriptorSetLayout(
        VK10.VK_SHADER_STAGE_COMPUTE_BIT, bindings, types,
    )
    val pipelineLayout: Long
    val pipelineCache: Long
    val sampler: Long

    init {
        var layout = VK10.VK_NULL_HANDLE
        var cache = VK10.VK_NULL_HANDLE
        try {
            layout = context.createPipelineLayout(
                VK10.VK_SHADER_STAGE_COMPUTE_BIT, Int.SIZE_BYTES,
                *listOfNotNull(descriptorLayout, textureLayout).toLongArray(),
            )
            cache = context.createPipelineCache()
            sampler = context.createSampler(VK10.VK_FILTER_NEAREST, maxLod = VK10.VK_LOD_CLAMP_NONE)
            pipelineLayout = layout
            pipelineCache = cache
        } catch (failure: Throwable) {
            if (cache != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineCache(device, cache, null)
            if (layout != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineLayout(device, layout, null)
            VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
            throw failure
        }
    }

    override fun close() {
        VK10.vkDestroySampler(device, sampler, null)
        VK10.vkDestroyPipelineCache(device, pipelineCache, null)
        VK10.vkDestroyPipelineLayout(device, pipelineLayout, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
    }
}

internal inline fun VkCommandBuffer.pushDescriptors(
    bindPoint: Int, layout: Long, count: Int, textureSet: Long?,
    write: (MemoryStack, VkWriteDescriptorSet.Buffer) -> Unit,
) {
    MemoryStack.stackPush().use { stack ->
        val writes = VkWriteDescriptorSet.calloc(count, stack)
        write(stack, writes)
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(this, bindPoint, layout, 0, writes.flip())
        if (textureSet != null) {
            VK10.vkCmdBindDescriptorSets(this, bindPoint, layout, 1, stack.longs(textureSet), null)
        }
    }
}

internal fun VkCommandBuffer.pushComputeInt(layout: Long, value: Int) {
    MemoryStack.stackPush().use { stack ->
        VK10.vkCmdPushConstants(this, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(value))
    }
}

internal fun VkCommandBuffer.pushComputeConstants(layout: Long, data: ByteBuffer) {
    VK10.vkCmdPushConstants(this, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, data)
}

internal fun VkCommandBuffer.dispatchGroups(x: Int, y: Int, z: Int = 1) {
    VK10.vkCmdDispatch(this, x, y, z)
}

internal fun VkCommandBuffer.dispatchIndirect(buffer: Long, offset: Long) {
    VK10.vkCmdDispatchIndirect(this, buffer, offset)
}

package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkWriteDescriptorSet
import java.nio.ByteBuffer

class PushLayout(
    context: VulkanContext,
    val stage: Int,
    bindings: List<Int>,
    types: List<Int>,
    val pushBytes: Int = 0,
    extraSetLayout: Long = VK10.VK_NULL_HANDLE,
    withCache: Boolean = false,
) : AutoCloseable {
    private val device = context.vkDevice
    private val descriptorLayout = context.createPushDescriptorSetLayout(stage, bindings, types)
    val handle: Long
    val cache: Long

    init {
        var layout = VK10.VK_NULL_HANDLE
        var createdCache = VK10.VK_NULL_HANDLE
        try {
            val sets = if (extraSetLayout != VK10.VK_NULL_HANDLE) {
                longArrayOf(descriptorLayout, extraSetLayout)
            } else {
                longArrayOf(descriptorLayout)
            }
            layout = context.createPipelineLayout(stage, pushBytes, *sets)
            if (withCache) createdCache = context.createPipelineCache()
        } catch (failure: Throwable) {
            if (createdCache != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineCache(device, createdCache, null)
            if (layout != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineLayout(device, layout, null)
            VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
            throw failure
        }
        handle = layout
        cache = createdCache
    }

    inline fun pushDescriptors(
        commandBuffer: VkCommandBuffer,
        bindPoint: Int,
        count: Int,
        extraSet: Long = VK10.VK_NULL_HANDLE,
        write: (MemoryStack, VkWriteDescriptorSet.Buffer) -> Unit,
    ) {
        MemoryStack.stackPush().use { stack ->
            val writes = VkWriteDescriptorSet.calloc(count, stack)
            write(stack, writes)
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(commandBuffer, bindPoint, handle, 0, writes.flip())
            if (extraSet != VK10.VK_NULL_HANDLE) {
                VK10.vkCmdBindDescriptorSets(commandBuffer, bindPoint, handle, 1, stack.longs(extraSet), null)
            }
        }
    }

    fun pushConstants(commandBuffer: VkCommandBuffer, data: ByteBuffer) {
        VK10.vkCmdPushConstants(commandBuffer, handle, stage, 0, data)
    }

    fun pushInt(commandBuffer: VkCommandBuffer, value: Int) {
        MemoryStack.stackPush().use { stack ->
            VK10.vkCmdPushConstants(commandBuffer, handle, stage, 0, stack.ints(value))
        }
    }

    override fun close() {
        if (cache != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineCache(device, cache, null)
        VK10.vkDestroyPipelineLayout(device, handle, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
    }
}

internal fun VkCommandBuffer.pushComputeConstants(layout: Long, data: ByteBuffer) {
    VK10.vkCmdPushConstants(this, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, data)
}

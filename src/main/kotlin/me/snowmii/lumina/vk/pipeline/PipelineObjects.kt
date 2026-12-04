package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkShaderModuleCreateInfo

fun readShader(resource: String): ByteArray {
    val stream = VulkanContext::class.java.classLoader.getResourceAsStream(resource) ?: error("Missing $resource")
    return stream.use { it.readAllBytes() }
}

internal class ShaderModule(context: VulkanContext, spirv: ByteArray) : AutoCloseable {
    private val device = context.requireVkDevice()
    val handle: Long = create(spirv)

    override fun close() = VK10.vkDestroyShaderModule(device, handle, null)

    private fun create(spirv: ByteArray): Long {
        val code = MemoryUtil.memAlloc(spirv.size).put(spirv).flip()
        try {
            MemoryStack.stackPush().use { stack ->
                val info = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                    .pCode(code)
                val handle = stack.mallocLong(1)
                VulkanMemory.checkVk(VK10.vkCreateShaderModule(device, info, null, handle), "vkCreateShaderModule")
                return handle[0]
            }
        } finally {
            MemoryUtil.memFree(code)
        }
    }
}

/** A layout for descriptors that are pushed into the command buffer; `types` matches `bindings` by position. */
internal fun VulkanContext.createPushDescriptorSetLayout(stage: Int, bindings: List<Int>, types: List<Int>): Long =
    MemoryStack.stackPush().use { stack ->
        val entries = VkDescriptorSetLayoutBinding.calloc(bindings.size, stack)
        for ((index, binding) in bindings.withIndex()) {
            entries[index].binding(binding).descriptorType(types[index]).descriptorCount(1).stageFlags(stage)
        }
        val info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
            .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
            .pBindings(entries)
        val handle = stack.mallocLong(1)
        val result = VK10.vkCreateDescriptorSetLayout(requireVkDevice(), info, null, handle)
        VulkanMemory.checkVk(result, "vkCreateDescriptorSetLayout")
        handle[0]
    }

internal fun VulkanContext.createPipelineLayout(stage: Int, pushBytes: Int, vararg setLayouts: Long): Long =
    MemoryStack.stackPush().use { stack ->
        val range = VkPushConstantRange.calloc(1, stack).stageFlags(stage).offset(0).size(pushBytes)
        val info = VkPipelineLayoutCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
            .pPushConstantRanges(range)
        if (setLayouts.isNotEmpty()) info.pSetLayouts(stack.longs(*setLayouts))
        val handle = stack.mallocLong(1)
        val result = VK10.vkCreatePipelineLayout(requireVkDevice(), info, null, handle)
        VulkanMemory.checkVk(result, "vkCreatePipelineLayout")
        handle[0]
    }

internal fun VulkanContext.createPipelineCache(): Long = MemoryStack.stackPush().use { stack ->
    val info = VkPipelineCacheCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO)
    val handle = stack.mallocLong(1)
    VulkanMemory.checkVk(VK10.vkCreatePipelineCache(requireVkDevice(), info, null, handle), "vkCreatePipelineCache")
    handle[0]
}

package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.VulkanMemory.checkVk
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCopyDescriptorSet
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutBindingFlagsCreateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkDescriptorSetVariableDescriptorCountAllocateInfo
import org.lwjgl.vulkan.VkPhysicalDeviceDescriptorIndexingProperties
import org.lwjgl.vulkan.VkPhysicalDeviceMaintenance3Properties
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkWriteDescriptorSet

internal class TextureTable(
    private val context: VulkanContext,
    pushedDescriptors: Int,
    requestedMaxCapacity: Int,
    reservedMinimum: Int,
) : AutoCloseable {
    private class Allocation(val pool: Long, val set: Long, val capacity: Int)

    private val device = context.requireVkDevice()
    val maxCapacity = descriptorCapacity(pushedDescriptors, requestedMaxCapacity, reservedMinimum)
    val layout = createLayout()
    private var allocation: Allocation? = null
    val set: Long get() = checkNotNull(allocation).set
    val capacity: Int get() = allocation?.capacity ?: 0

    private fun allocate(capacity: Int): Allocation = MemoryStack.stackPush().use { stack ->
        val size = VkDescriptorPoolSize.calloc(1, stack)
            .type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(capacity)
        val create = VkDescriptorPoolCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
            .flags(VK12.VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT)
            .maxSets(1).pPoolSizes(size)
        val handle = stack.mallocLong(1)
        checkVk(VK10.vkCreateDescriptorPool(device, create, null, handle), "vkCreateDescriptorPool")
        val pool = handle[0]
        try {
            val count = VkDescriptorSetVariableDescriptorCountAllocateInfo.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO)
                .pDescriptorCounts(stack.ints(capacity))
            val allocate = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .pNext(count.address()).descriptorPool(pool).pSetLayouts(stack.longs(layout))
            checkVk(VK10.vkAllocateDescriptorSets(device, allocate, handle), "vkAllocateDescriptorSets")
            Allocation(pool, handle[0], capacity)
        } catch (failure: Throwable) {
            VK10.vkDestroyDescriptorPool(device, pool, null)
            throw failure
        }
    }

    fun resize(newCapacity: Int, usedEntries: Int) {
        val previous = allocation
        val next = allocate(newCapacity)
        if (previous != null) {
            try {
                copyEntries(previous, next, usedEntries)
            } catch (failure: Throwable) {
                destroyAllocation(next)
                throw failure
            }
            context.retire(context.lastSubmittedToken()) { destroyAllocation(previous) }
        }
        allocation = next
    }

    private fun copyEntries(source: Allocation, destination: Allocation, count: Int) =
        MemoryStack.stackPush().use { stack ->
            // vkUpdateDescriptorSets permits copies of destroyed and uninitialized entries in unused slots.
            val copies = VkCopyDescriptorSet.calloc(1, stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET).srcSet(source.set).dstSet(destination.set)
                .descriptorCount(count)
            VK10.vkUpdateDescriptorSets(device, null, copies)
        }

    fun writeImage(index: Int, view: Long) = MemoryStack.stackPush().use { stack ->
        val info = VkDescriptorImageInfo.calloc(1, stack)
            .imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
        val write = VkWriteDescriptorSet.calloc(1, stack)
            .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
            .dstSet(set).dstBinding(0).dstArrayElement(index).descriptorCount(1)
            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).pImageInfo(info)
        VK10.vkUpdateDescriptorSets(device, write, null)
    }

    private fun createLayout(): Long = MemoryStack.stackPush().use { stack ->
        val stages = VK10.VK_SHADER_STAGE_COMPUTE_BIT or if (context.rayTracingPipelineEnabled) {
            KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR or
                KHRRayTracingPipeline.VK_SHADER_STAGE_ANY_HIT_BIT_KHR or
                KHRRayTracingPipeline.VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR or
                KHRRayTracingPipeline.VK_SHADER_STAGE_MISS_BIT_KHR
        } else 0
        val binding = VkDescriptorSetLayoutBinding.calloc(1, stack)
            .binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
            .descriptorCount(maxCapacity).stageFlags(stages)
        val flags = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack)
            .sType(VK12.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO)
            .pBindingFlags(
                stack.ints(
                    VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT or
                        VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT or
                        VK12.VK_DESCRIPTOR_BINDING_VARIABLE_DESCRIPTOR_COUNT_BIT,
                ),
            )
        val create = VkDescriptorSetLayoutCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
            .flags(VK12.VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT)
            .pNext(flags.address()).pBindings(binding)
        val handle = stack.mallocLong(1)
        checkVk(VK10.vkCreateDescriptorSetLayout(device, create, null, handle), "vkCreateDescriptorSetLayout")
        handle[0]
    }

    private fun descriptorCapacity(
        pushedDescriptors: Int, requestedMaxCapacity: Int, reservedMinimum: Int,
    ): Int = MemoryStack.stackPush().use { stack ->
        val maintenance = VkPhysicalDeviceMaintenance3Properties.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES)
        val indexing = VkPhysicalDeviceDescriptorIndexingProperties.calloc(stack)
            .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_INDEXING_PROPERTIES)
            .pNext(maintenance.address())
        val properties = VkPhysicalDeviceProperties2.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2).pNext(indexing.address())
        VK11.vkGetPhysicalDeviceProperties2(context.requireVkPhysicalDevice(), properties)
        minOf(
            indexing.maxDescriptorSetUpdateAfterBindSampledImages().toUInt().toLong() - pushedDescriptors,
            indexing.maxPerStageDescriptorUpdateAfterBindSampledImages().toUInt().toLong() - pushedDescriptors,
            indexing.maxPerStageUpdateAfterBindResources().toUInt().toLong() - pushedDescriptors,
            // The geometric series of pending pools must fit maxUpdateAfterBindDescriptorsInAllPools.
            java.lang.Long.highestOneBit(indexing.maxUpdateAfterBindDescriptorsInAllPools().toUInt().toLong() / 2),
            maintenance.maxPerSetDescriptors().toUInt().toLong(),
            requestedMaxCapacity.toLong(),
        ).also {
            check(it >= reservedMinimum) { "Device cannot bind the tracer's reserved sampled-image descriptors" }
        }.toInt()
    }

    private fun destroyAllocation(allocation: Allocation) = VK10.vkDestroyDescriptorPool(device, allocation.pool, null)

    override fun close() {
        allocation?.let(::destroyAllocation)
        VK10.vkDestroyDescriptorSetLayout(device, layout, null)
    }
}

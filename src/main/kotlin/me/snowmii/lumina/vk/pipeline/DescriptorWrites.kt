package me.snowmii.lumina.vk.pipeline

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkWriteDescriptorSet
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR

/* Each call fills one entry saying "shader input `binding` is this resource". Images are in GENERAL layout. */

fun VkWriteDescriptorSet.uniformBuffer(stack: MemoryStack, binding: Int, buffer: Long, offset: Long, size: Long) =
    buffer(stack, binding, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, buffer, offset, size)

fun VkWriteDescriptorSet.storageBuffer(stack: MemoryStack, binding: Int, buffer: Long, offset: Long, size: Long) =
    buffer(stack, binding, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, buffer, offset, size)

fun VkWriteDescriptorSet.combinedImage(stack: MemoryStack, binding: Int, view: Long, sampler: Long) =
    image(stack, binding, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, view, sampler)

fun VkWriteDescriptorSet.storageImage(stack: MemoryStack, binding: Int, view: Long) =
    image(stack, binding, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, view, VK10.VK_NULL_HANDLE)

fun VkWriteDescriptorSet.sampler(stack: MemoryStack, binding: Int, sampler: Long) {
    header(binding, VK10.VK_DESCRIPTOR_TYPE_SAMPLER)
    pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(sampler))
}

fun VkWriteDescriptorSet.accelerationStructure(stack: MemoryStack, binding: Int, handle: Long) {
    val info = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
        .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR)
        .pAccelerationStructures(stack.longs(handle))
    header(binding, KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
    pNext(info.address())
}

private fun VkWriteDescriptorSet.header(binding: Int, type: Int) {
    sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstBinding(binding).descriptorCount(1).descriptorType(type)
}

private fun VkWriteDescriptorSet.buffer(stack: MemoryStack, binding: Int, type: Int, buffer: Long, offset: Long, size: Long) {
    val info = VkDescriptorBufferInfo.calloc(1, stack)
    info[0].buffer(buffer).offset(offset).range(size)
    header(binding, type)
    pBufferInfo(info)
}

private fun VkWriteDescriptorSet.image(stack: MemoryStack, binding: Int, type: Int, view: Long, sampler: Long) {
    val info = VkDescriptorImageInfo.calloc(1, stack)
    info[0].sampler(sampler).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
    header(binding, type)
    pImageInfo(info)
}

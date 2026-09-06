package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.gi.HardwareGiverTakerGiLayout
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.ImageBinding
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanMemory
import me.snowmii.vklib.imageBindingOf
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkSamplerCreateInfo
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkWriteDescriptorSet
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR
import java.nio.ByteBuffer
import kotlin.math.max

data class StorageBufferBinding(val handle: Long, val offset: Long = 0L, val size: Long = VK10.VK_WHOLE_SIZE)

class HardwareRayPipeline(
    context: VulkanContext,
    private val shaderResource: String,
    private val descriptorCount: Int,
    private val tlasBinding: Int,
    private val geometryTableBinding: Int,
    private val extraStorageBufferBindings: Set<Int>,
) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()
    private val shaderModule: Long
    private val descriptorSetLayout: Long
    private val pipelineLayout: Long
    private val pipeline: Long
    private val descriptorPool: Long
    private val descriptorSets: LongArray
    private val sampler: Long
    private val settingsRing: Array<DeviceBuffer>
    private var frameSlot = 0
    private val physicalDevice = context.requireVkPhysicalDevice()
    private val extraStorageImageBindings = HardwareGiverTakerGiLayout.STORAGE_IMAGE_BINDINGS
    private val storageBufferBindings = buildSet {
        if (geometryTableBinding >= 0) add(geometryTableBinding)
        addAll(extraStorageBufferBindings)
    }

    init {
        require(extraStorageBufferBindings.none { it < 5 || it >= descriptorCount || it == tlasBinding || it == geometryTableBinding })
        val spirv = loadSpirv()
        shaderModule = createShaderModule(spirv)
        val layoutBindings = VkDescriptorSetLayoutBinding.calloc(descriptorCount)
        try {
            layoutBindings[0].binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                .descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            for (binding in 1..2) {
                layoutBindings[binding].binding(binding).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            }
            layoutBindings[3].binding(3).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            layoutBindings[4].binding(4).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            for (binding in 5..<descriptorCount) {
                val type = when (binding) {
                    tlasBinding -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
                    in storageBufferBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                    in extraStorageImageBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                    else -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                }
                layoutBindings[binding].binding(binding).descriptorType(type)
                    .descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            }
            descriptorSetLayout = createDescriptorSetLayout(layoutBindings)
            pipelineLayout = createPipelineLayout(descriptorSetLayout)
            pipeline = createComputePipeline(shaderModule, pipelineLayout)
            descriptorPool = createDescriptorPool()
            descriptorSets = LongArray(SETTINGS_RING) { allocateDescriptorSet(descriptorSetLayout) }
        } finally {
            layoutBindings.free()
        }
        sampler = createSampler()
        settingsRing = Array(SETTINGS_RING) {
            DeviceBuffer.create(
                device,
                physicalDevice,
                SETTINGS_SIZE.toLong(),
                VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                false,
            )
        }
    }

    fun writeSettings(data: ByteBuffer, slot: Int) {
        require(slot in 0..<SETTINGS_RING) { "invalid descriptor ring slot $slot" }
        frameSlot = slot
        settingsRing[frameSlot].write(device, data)
    }

    fun updateFrameBindings(
        albedo: ImageBinding,
        normal: ImageBinding,
        output: ImageBinding,
        hitDistanceOutput: ImageBinding? = null,
        tlas: Long = 0L,
        geometryTable: Long = 0L,
        geometryTableOffset: Long = 0L,
        geometryTableSize: Long = VK10.VK_WHOLE_SIZE,
        extraTextures: List<ImageBinding> = emptyList(),
        extraStorageBuffers: Map<Int, StorageBufferBinding> = emptyMap(),
        extraStorageImages: Map<Int, ImageBinding> = emptyMap(),
    ) {
        MemoryStack.stackPush().use { stack ->
            val textureSlots = (5..<descriptorCount).count {
                it !in storageBufferBindings && it !in extraStorageImageBindings && it != tlasBinding
            }
            check(extraTextures.size == textureSlots) {
                "expected $textureSlots textures, got ${extraTextures.size}"
            }
            check(extraStorageBuffers.keys == extraStorageBufferBindings) {
                "expected storage buffers $extraStorageBufferBindings, got ${extraStorageBuffers.keys}"
            }
            check(extraStorageImages.keys == extraStorageImageBindings) { "storage image bindings do not match pipeline" }
            val set = descriptorSets[frameSlot]
            val writes = VkWriteDescriptorSet.calloc(descriptorCount, stack)
            writeUniformBuffer(stack, writes, set, settingsRing[frameSlot].handle())
            writeCombinedImage(stack, writes, set, 1, albedo.view, sampler)
            writeCombinedImage(stack, writes, set, 2, normal.view, sampler)
            writeStorageImage(stack, writes, set, 3, (hitDistanceOutput ?: output).view)
            writeStorageImage(stack, writes, set, 4, output.view)
            var texIndex = 0
            for (binding in 5..<descriptorCount) {
                when (binding) {
                    tlasBinding -> writeAccelerationStructure(stack, writes, set, binding, tlas)
                    geometryTableBinding -> writeStorageBuffer(
                        stack, writes, set, binding, geometryTable, geometryTableOffset, geometryTableSize,
                    )
                    in extraStorageBufferBindings -> extraStorageBuffers.getValue(binding).let { buffer ->
                        writeStorageBuffer(stack, writes, set, binding, buffer.handle, buffer.offset, buffer.size)
                    }
                    in extraStorageImageBindings -> writeStorageImage(
                        stack, writes, set, binding, extraStorageImages.getValue(binding).view,
                    )
                    else -> {
                        writeCombinedImage(stack, writes, set, binding, extraTextures[texIndex].view, sampler)
                        texIndex++
                    }
                }
            }
            VK10.vkUpdateDescriptorSets(device, writes, null)
        }
    }

    private fun writeStorageBuffer(
        stack: MemoryStack,
        writes: VkWriteDescriptorSet.Buffer,
        set: Long,
        binding: Int,
        buffer: Long,
        offset: Long = 0L,
        range: Long = VK10.VK_WHOLE_SIZE,
    ) {
        val info = VkDescriptorBufferInfo.calloc(1, stack)
        info.get(0).buffer(buffer).offset(offset).range(range)
        writes[binding].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[binding].dstSet(set)
        writes[binding].dstBinding(binding)
        writes[binding].descriptorCount(1)
        writes[binding].descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
        writes[binding].pBufferInfo(info)
    }

    private fun writeAccelerationStructure(
        stack: MemoryStack,
        writes: VkWriteDescriptorSet.Buffer,
        set: Long,
        binding: Int,
        tlas: Long,
    ) {
        val asInfo = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
        asInfo.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR)
        asInfo.pAccelerationStructures(stack.longs(tlas))
        writes[binding].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[binding].dstSet(set)
        writes[binding].dstBinding(binding)
        writes[binding].descriptorCount(1)
        writes[binding].descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
        writes[binding].pNext(asInfo.address())
    }

    fun dispatch(commandBuffer: VkCommandBuffer, width: Int, height: Int) {
        dispatchGroups(commandBuffer, (width + 7) / 8, (height + 7) / 8, 1)
    }

    /** Dispatch explicit workgroup counts for non-image compute passes. */
    fun dispatchGroups(commandBuffer: VkCommandBuffer, groupsX: Int, groupsY: Int, groupsZ: Int) {
        require(groupsX >= 0 && groupsY >= 0 && groupsZ >= 0) { "dispatch groups must be non-negative" }
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
        VK10.vkCmdBindDescriptorSets(
            commandBuffer,
            VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
            pipelineLayout,
            0,
            longArrayOf(descriptorSets[frameSlot]),
            intArrayOf(),
        )
        VK10.vkCmdDispatch(commandBuffer, groupsX, groupsY, groupsZ)
    }

    private fun writeUniformBuffer(
        stack: MemoryStack,
        writes: VkWriteDescriptorSet.Buffer,
        set: Long,
        buffer: Long,
    ) {
        val info = VkDescriptorBufferInfo.calloc(1, stack)
        info.get(0).buffer(buffer).offset(0).range(SETTINGS_SIZE.toLong())
        writes[0].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[0].dstSet(set)
        writes[0].dstBinding(0)
        writes[0].descriptorCount(1)
        writes[0].descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
        writes[0].pBufferInfo(info)
    }

    private fun writeCombinedImage(
        stack: MemoryStack,
        writes: VkWriteDescriptorSet.Buffer,
        set: Long,
        binding: Int,
        view: Long,
        sampler: Long,
    ) {
        val info = VkDescriptorImageInfo.calloc(1, stack)
        info.get(0).sampler(sampler).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
        writes[binding].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[binding].dstSet(set)
        writes[binding].dstBinding(binding)
        writes[binding].descriptorCount(1)
        writes[binding].descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
        writes[binding].pImageInfo(info)
    }

    private fun writeStorageImage(
        stack: MemoryStack,
        writes: VkWriteDescriptorSet.Buffer,
        set: Long,
        binding: Int,
        view: Long,
    ) {
        val info = VkDescriptorImageInfo.calloc(1, stack)
        info.get(0).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
        writes[binding].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[binding].dstSet(set)
        writes[binding].dstBinding(binding)
        writes[binding].descriptorCount(1)
        writes[binding].descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
        writes[binding].pImageInfo(info)
    }

    private fun loadSpirv(): ByteBuffer {
        val stream = javaClass.classLoader.getResourceAsStream(shaderResource)
            ?: error("Missing $shaderResource")
        return stream.use { input ->
            val bytes = input.readAllBytes()
            MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        }
    }

    private fun createShaderModule(spirv: ByteBuffer): Long {
        val createInfo = VkShaderModuleCreateInfo.calloc()
        val handle = MemoryUtil.memAllocLong(1)
        return try {
            createInfo.sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
            createInfo.pCode(spirv)
            VulkanMemory.checkVk(VK10.vkCreateShaderModule(device, createInfo, null, handle), "vkCreateShaderModule")
            handle.get(0)
        } finally {
            createInfo.free()
            MemoryUtil.memFree(spirv)
            MemoryUtil.memFree(handle)
        }
    }

    private fun createDescriptorSetLayout(bindings: VkDescriptorSetLayoutBinding.Buffer): Long {
        val createInfo = VkDescriptorSetLayoutCreateInfo.calloc()
        val handle = MemoryUtil.memAllocLong(1)
        return try {
            createInfo.sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
            createInfo.pBindings(bindings)
            VulkanMemory.checkVk(VK10.vkCreateDescriptorSetLayout(device, createInfo, null, handle), "vkCreateDescriptorSetLayout")
            handle.get(0)
        } finally {
            createInfo.free()
            MemoryUtil.memFree(handle)
        }
    }

    private fun createPipelineLayout(setLayout: Long): Long {
        val createInfo = VkPipelineLayoutCreateInfo.calloc()
        val handle = MemoryUtil.memAllocLong(1)
        val setLayouts = MemoryUtil.memAllocLong(1).put(0, setLayout)
        return try {
            createInfo.sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
            createInfo.pSetLayouts(setLayouts)
            VulkanMemory.checkVk(VK10.vkCreatePipelineLayout(device, createInfo, null, handle), "vkCreatePipelineLayout")
            handle.get(0)
        } finally {
            createInfo.free()
            MemoryUtil.memFree(setLayouts)
            MemoryUtil.memFree(handle)
        }
    }

    private fun createComputePipeline(shaderModule: Long, pipelineLayout: Long): Long {
        val stage = VkPipelineShaderStageCreateInfo.calloc(1)
        val createInfo = VkComputePipelineCreateInfo.calloc(1)
        val handle = LongArray(1)
        val entryPoint = MemoryUtil.memASCII("main")
        return try {
            stage[0].sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
            stage[0].stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            stage[0].module(shaderModule)
            stage[0].pName(entryPoint)
            createInfo[0].sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
            createInfo[0].stage(stage[0])
            createInfo[0].layout(pipelineLayout)
            VulkanMemory.checkVk(VK10.vkCreateComputePipelines(device, 0L, createInfo, null, handle), "vkCreateComputePipelines")
            handle[0]
        } finally {
            stage.free()
            createInfo.free()
            MemoryUtil.memFree(entryPoint)
        }
    }

    private fun createDescriptorPool(): Long {
        val sizes = VkDescriptorPoolSize.calloc(5)
        val createInfo = VkDescriptorPoolCreateInfo.calloc()
        val handle = MemoryUtil.memAllocLong(1)
        return try {
            val sets = SETTINGS_RING
            sizes[0].type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(sets)
            sizes[1].type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(sets * max(1, descriptorCount))
            sizes[2].type(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(sets * (2 + extraStorageImageBindings.size))
            sizes[3].type(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(sets)
            sizes[4].type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(sets * max(1, storageBufferBindings.size))
            createInfo.sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
            createInfo.maxSets(sets)
            createInfo.pPoolSizes(sizes)
            VulkanMemory.checkVk(VK10.vkCreateDescriptorPool(device, createInfo, null, handle), "vkCreateDescriptorPool")
            handle.get(0)
        } finally {
            sizes.free()
            createInfo.free()
            MemoryUtil.memFree(handle)
        }
    }

    private fun allocateDescriptorSet(setLayout: Long): Long {
        val allocateInfo = VkDescriptorSetAllocateInfo.calloc()
        val handle = MemoryUtil.memAllocLong(1)
        val setLayouts = MemoryUtil.memAllocLong(1).put(0, setLayout)
        return try {
            allocateInfo.sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
            allocateInfo.descriptorPool(descriptorPool)
            allocateInfo.pSetLayouts(setLayouts)
            VulkanMemory.checkVk(VK10.vkAllocateDescriptorSets(device, allocateInfo, handle), "vkAllocateDescriptorSets")
            handle.get(0)
        } finally {
            allocateInfo.free()
            MemoryUtil.memFree(setLayouts)
            MemoryUtil.memFree(handle)
        }
    }

    private fun createSampler(): Long {
        val createInfo = VkSamplerCreateInfo.calloc()
        val handle = MemoryUtil.memAllocLong(1)
        return try {
            createInfo.sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
            createInfo.magFilter(VK10.VK_FILTER_NEAREST)
            createInfo.minFilter(VK10.VK_FILTER_NEAREST)
            createInfo.addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            createInfo.addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            createInfo.addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            VulkanMemory.checkVk(VK10.vkCreateSampler(device, createInfo, null, handle), "vkCreateSampler")
            handle.get(0)
        } finally {
            createInfo.free()
            MemoryUtil.memFree(handle)
        }
    }

    override fun close() {
        settingsRing.forEach { it.destroy(device) }
        VK10.vkDestroySampler(device, sampler, null)
        VK10.vkDestroyDescriptorPool(device, descriptorPool, null)
        VK10.vkDestroyPipeline(device, pipeline, null)
        VK10.vkDestroyPipelineLayout(device, pipelineLayout, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null)
        VK10.vkDestroyShaderModule(device, shaderModule, null)
    }

    companion object {
        const val SETTINGS_RING = 3
        const val SETTINGS_SIZE = 256
    }
}

fun requireBinding(view: GpuTextureView?): ImageBinding =
    imageBindingOf(view) ?: error("Vulkan image binding required for hardware ray tracing")

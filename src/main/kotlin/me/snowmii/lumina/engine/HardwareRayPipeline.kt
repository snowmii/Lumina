package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import me.snowmii.lumina.vk.imageBindingOf
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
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
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR
import org.lwjgl.vulkan.VkPipelineInfoKHR
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkSamplerCreateInfo
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import org.lwjgl.vulkan.VkWriteDescriptorSet
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR
import java.nio.ByteBuffer
import kotlin.math.max

internal val PIPELINE_STATS = java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")

data class StorageBufferBinding(val handle: Long, val offset: Long = 0L, val size: Long = VK10.VK_WHOLE_SIZE)

class HardwareRayPipeline(
    private val context: VulkanContext,
    val shaderResource: String,
    private val descriptorCount: Int,
    private val tlasBinding: Int,
    private val geometryTableBinding: Int,
    private val extraStorageBufferBindings: Set<Int>,
    private val extraStorageImageBindings: Set<Int> = PathTraceLayout.STORAGE_IMAGE_BINDINGS,
    private val omittedBindings: Set<Int> = emptySet(),
    private val bindingSource: HardwareRayPipeline? = null,
) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()
    private var shaderModule: Long
    private val descriptorSetLayout: Long
    private val pipelineLayout: Long
    private val pipelines = HashMap<Int, Long>()
    private var pipeline = 0L
    private val descriptorPool: Long
    private val descriptorSets: LongArray
    private val sampler: Long
    private val settingsRing: Array<DeviceBuffer>
    private var frameSlot = 0
    private var settingsBinding = 0L
    private val cachedBindings = arrayOfNulls<FrameBindings>(SETTINGS_RING)
    private val physicalDevice = context.requireVkPhysicalDevice()
    private val storageBufferBindings = buildSet {
        if (geometryTableBinding >= 0) add(geometryTableBinding)
        addAll(extraStorageBufferBindings)
    }
    private val presentBindings = (0..<descriptorCount).filter { it !in omittedBindings }
    private val writeIndex = IntArray(descriptorCount) { presentBindings.indexOf(it) }
    private val bindingTypes = presentBindings.map { binding ->
        when (binding) {
            0 -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
            4 -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            tlasBinding -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
            in storageBufferBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            in extraStorageImageBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            else -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        }
    }

    init {
        require(extraStorageBufferBindings.none { it < 5 || it >= descriptorCount || it == tlasBinding || it == geometryTableBinding })
        require(omittedBindings.none { it == 0 || it == 4 || it == tlasBinding || it in storageBufferBindings || it in extraStorageImageBindings })
        shaderModule = createShaderModule(spirvBuffer(classpathSpirv()))
        val layoutBindings = VkDescriptorSetLayoutBinding.calloc(presentBindings.size)
        try {
            for ((index, binding) in presentBindings.withIndex()) {
                layoutBindings[index].binding(binding).descriptorType(bindingTypes[index])
                    .descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            }
            descriptorSetLayout = createDescriptorSetLayout(layoutBindings)
            pipelineLayout = createPipelineLayout(descriptorSetLayout)
            pipeline = createComputePipeline(shaderModule, pipelineLayout, 0).also { pipelines[0] = it }
            if (bindingSource == null) {
                descriptorPool = createDescriptorPool()
                descriptorSets = LongArray(SETTINGS_RING) { allocateDescriptorSet(descriptorSetLayout) }
            } else {
                require(bindingSource.bindingSource == null) { "binding source must own its descriptor sets" }
                require(bindingSource.presentBindings == presentBindings && bindingSource.bindingTypes == bindingTypes) {
                    "$shaderResource layout differs from ${bindingSource.shaderResource}"
                }
                descriptorPool = VK10.VK_NULL_HANDLE
                descriptorSets = bindingSource.descriptorSets
            }
        } finally {
            layoutBindings.free()
        }
        sampler = if (bindingSource == null) createSampler() else VK10.VK_NULL_HANDLE
        settingsRing = Array(if (bindingSource == null) SETTINGS_RING else 0) {
            DeviceBuffer.create(
                device,
                physicalDevice,
                SETTINGS_SIZE.toLong(),
                VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                false,
            ).also { it.mapPersistently(device) }
        }
    }

    fun writeSettings(data: ByteBuffer, slot: Int) {
        require(slot in 0..<SETTINGS_RING) { "invalid descriptor ring slot $slot" }
        frameSlot = slot
        settingsRing[frameSlot].write(device, data)
        settingsBinding = settingsRing[frameSlot].handle()
    }

    fun useSettingsOf(source: HardwareRayPipeline) {
        check(source.settingsBinding != 0L) { "source settings must be uploaded before sharing" }
        frameSlot = source.frameSlot
        settingsBinding = source.settingsBinding
    }

    fun updateFrameBindings(
        albedo: ImageBinding?,
        normal: ImageBinding?,
        output: ImageBinding,
        tlas: Long = 0L,
        geometryTable: Long = 0L,
        geometryTableOffset: Long = 0L,
        geometryTableSize: Long = VK10.VK_WHOLE_SIZE,
        extraTextures: List<ImageBinding> = emptyList(),
        extraStorageBuffers: Map<Int, StorageBufferBinding> = emptyMap(),
        extraStorageImages: Map<Int, ImageBinding> = emptyMap(),
    ) {
        check(bindingSource == null) { "$shaderResource binds the descriptor sets of ${bindingSource?.shaderResource}" }
        val previous = cachedBindings[frameSlot]
        val uniformBuffer = settingsBinding.takeIf { it != 0L } ?: settingsRing[frameSlot].handle()
        if (previous != null && previous.uniformBuffer == uniformBuffer
            && previous.albedo == albedo && previous.normal == normal
            && previous.output == output
            && previous.tlas == tlas && previous.geometryTable == geometryTable
            && previous.geometryTableOffset == geometryTableOffset && previous.geometryTableSize == geometryTableSize
            && previous.extraTextures == extraTextures && previous.extraStorageBuffers == extraStorageBuffers
            && previous.extraStorageImages == extraStorageImages) return
        MemoryStack.stackPush().use { stack ->
            val textureSlots = (5..<descriptorCount).count {
                it !in storageBufferBindings && it !in extraStorageImageBindings && it != tlasBinding && it !in omittedBindings
            }
            check(extraTextures.size == textureSlots) {
                "expected $textureSlots textures, got ${extraTextures.size}"
            }
            check(extraStorageBuffers.keys == extraStorageBufferBindings) {
                "expected storage buffers $extraStorageBufferBindings, got ${extraStorageBuffers.keys}"
            }
            check(extraStorageImages.keys == extraStorageImageBindings) { "storage image bindings do not match pipeline" }
            val set = descriptorSets[frameSlot]
            val writes = VkWriteDescriptorSet.calloc(presentBindings.size, stack)
            writeUniformBuffer(stack, writes, set, uniformBuffer)
            if (1 !in omittedBindings) writeCombinedImage(stack, writes, set, 1, requireNotNull(albedo).view, sampler)
            if (2 !in omittedBindings) writeCombinedImage(stack, writes, set, 2, requireNotNull(normal).view, sampler)
            writeStorageImage(stack, writes, set, 4, output.view)
            var texIndex = 0
            for (binding in 5..<descriptorCount) {
                when (binding) {
                    in omittedBindings -> Unit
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
        cachedBindings[frameSlot] = FrameBindings(uniformBuffer, albedo, normal, output, tlas,
            geometryTable, geometryTableOffset, geometryTableSize, extraTextures.toList(),
            extraStorageBuffers.toMap(), extraStorageImages.toMap())
    }

    private data class FrameBindings(
        val uniformBuffer: Long,
        val albedo: ImageBinding?,
        val normal: ImageBinding?,
        val output: ImageBinding,
        val tlas: Long,
        val geometryTable: Long,
        val geometryTableOffset: Long,
        val geometryTableSize: Long,
        val extraTextures: List<ImageBinding>,
        val extraStorageBuffers: Map<Int, StorageBufferBinding>,
        val extraStorageImages: Map<Int, ImageBinding>,
    )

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
        writes[writeIndex[binding]].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[writeIndex[binding]].dstSet(set)
        writes[writeIndex[binding]].dstBinding(binding)
        writes[writeIndex[binding]].descriptorCount(1)
        writes[writeIndex[binding]].descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
        writes[writeIndex[binding]].pBufferInfo(info)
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
        writes[writeIndex[binding]].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[writeIndex[binding]].dstSet(set)
        writes[writeIndex[binding]].dstBinding(binding)
        writes[writeIndex[binding]].descriptorCount(1)
        writes[writeIndex[binding]].descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
        writes[writeIndex[binding]].pNext(asInfo.address())
    }

    fun dispatch(commandBuffer: VkCommandBuffer, width: Int, height: Int, phase: Int = 0) {
        require(width >= 0 && height >= 0) { "dispatch dimensions must be non-negative" }
        dispatchGroups(commandBuffer, (width + 7) / 8, (height + 7) / 8, phase)
    }

    fun dispatchGroups(commandBuffer: VkCommandBuffer, groupsX: Int, groupsY: Int, phase: Int = 0) {
        require(groupsX >= 0 && groupsY >= 0) { "dispatch group counts must be non-negative" }
        bindDispatch(commandBuffer, phase)
        VK10.vkCmdDispatch(commandBuffer, groupsX, groupsY, 1)
    }

    fun dispatchIndirect(commandBuffer: VkCommandBuffer, buffer: Long, offset: Long, phase: Int = 0) {
        bindDispatch(commandBuffer, phase)
        VK10.vkCmdDispatchIndirect(commandBuffer, buffer, offset)
    }


    private fun bindDispatch(commandBuffer: VkCommandBuffer, phase: Int) {
        MemoryStack.stackPush().use { stack ->
            VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
            VK10.vkCmdBindDescriptorSets(
                commandBuffer,
                VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                pipelineLayout,
                0,
                stack.longs(descriptorSets[frameSlot]),
                null,
            )
            VK10.vkCmdPushConstants(
                commandBuffer,
                pipelineLayout,
                VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                0,
                stack.ints(phase),
            )
        }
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
        writes[writeIndex[binding]].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[writeIndex[binding]].dstSet(set)
        writes[writeIndex[binding]].dstBinding(binding)
        writes[writeIndex[binding]].descriptorCount(1)
        writes[writeIndex[binding]].descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
        writes[writeIndex[binding]].pImageInfo(info)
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
        writes[writeIndex[binding]].sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        writes[writeIndex[binding]].dstSet(set)
        writes[writeIndex[binding]].dstBinding(binding)
        writes[writeIndex[binding]].descriptorCount(1)
        writes[writeIndex[binding]].descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
        writes[writeIndex[binding]].pImageInfo(info)
    }

    private fun classpathSpirv(): ByteArray {
        val stream = javaClass.classLoader.getResourceAsStream(shaderResource)
            ?: error("Missing $shaderResource")
        return stream.use { it.readAllBytes() }
    }

    private fun spirvBuffer(bytes: ByteArray): ByteBuffer = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()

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
            MemoryStack.stackPush().use { stack ->
                val range = org.lwjgl.vulkan.VkPushConstantRange.calloc(1, stack)
                range[0].stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(4)
                createInfo.pPushConstantRanges(range)
                VulkanMemory.checkVk(VK10.vkCreatePipelineLayout(device, createInfo, null, handle), "vkCreatePipelineLayout")
            }
            handle.get(0)
        } finally {
            createInfo.free()
            MemoryUtil.memFree(setLayouts)
            MemoryUtil.memFree(handle)
        }
    }

    var specialization: Int = 0
        set(value) {
            field = value
            pipeline = pipelines.getOrPut(value) { createComputePipeline(shaderModule, pipelineLayout, value) }
        }

    fun reloadSpirv(bytes: ByteArray) {
        val module = createShaderModule(spirvBuffer(bytes))
        val rebuilt = HashMap<Int, Long>(pipelines.size)
        try {
            for (spec in pipelines.keys) rebuilt[spec] = createComputePipeline(module, pipelineLayout, spec)
        } catch (failure: Throwable) {
            rebuilt.values.forEach { VK10.vkDestroyPipeline(device, it, null) }
            VK10.vkDestroyShaderModule(device, module, null)
            throw failure
        }
        val retiredModule = shaderModule
        val retiredPipelines = pipelines.values.toList()
        shaderModule = module
        pipelines.clear()
        pipelines.putAll(rebuilt)
        pipeline = pipelines.getValue(specialization)
        context.retire(context.lastSubmittedToken()) {
            retiredPipelines.forEach { VK10.vkDestroyPipeline(device, it, null) }
            VK10.vkDestroyShaderModule(device, retiredModule, null)
        }
    }

    private fun createComputePipeline(shaderModule: Long, pipelineLayout: Long, specValue: Int): Long {
        val stage = VkPipelineShaderStageCreateInfo.calloc(1)
        val createInfo = VkComputePipelineCreateInfo.calloc(1)
        val handle = LongArray(1)
        val entryPoint = MemoryUtil.memASCII("main")
        return try { MemoryStack.stackPush().use { stack ->
            stage[0].sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
            stage[0].stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
            stage[0].module(shaderModule)
            stage[0].pName(entryPoint)
            val specEntry = VkSpecializationMapEntry.calloc(1, stack).constantID(0).offset(0).size(4)
            stage[0].pSpecializationInfo(VkSpecializationInfo.calloc(stack).pMapEntries(specEntry)
                .pData(stack.malloc(4).putInt(0, specValue)))
            createInfo[0].sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
            createInfo[0].stage(stage[0])
            createInfo[0].layout(pipelineLayout)
            if (PIPELINE_STATS) createInfo[0].flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
            VulkanMemory.checkVk(VK10.vkCreateComputePipelines(device, 0L, createInfo, null, handle), "vkCreateComputePipelines")
            if (PIPELINE_STATS) logPipelineStatistics(handle[0], specValue)
            handle[0]
        } } finally {
            stage.free()
            createInfo.free()
            MemoryUtil.memFree(entryPoint)
        }
    }

    private fun logPipelineStatistics(pipeline: Long, specValue: Int) = MemoryStack.stackPush().use { stack ->
        val info = VkPipelineInfoKHR.calloc(stack).sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_INFO_KHR)
            .pipeline(pipeline)
        val count = stack.mallocInt(1)
        KHRPipelineExecutableProperties.vkGetPipelineExecutablePropertiesKHR(device, info, count, null)
        for (executable in 0..<count.get(0)) {
            val exec = VkPipelineExecutableInfoKHR.calloc(stack)
                .sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_INFO_KHR)
                .pipeline(pipeline).executableIndex(executable)
            val statCount = stack.mallocInt(1)
            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, statCount, null)
            val stats = VkPipelineExecutableStatisticKHR.calloc(statCount.get(0), stack)
            stats.forEach { it.sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_STATISTIC_KHR) }
            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, statCount, stats)
            val text = stats.joinToString(", ") { s ->
                val value = when (s.format()) {
                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR -> s.value().b32().toString()
                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR -> s.value().i64().toString()
                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR -> s.value().u64().toString()
                    else -> s.value().f64().toString()
                }
                "${s.nameString()}=$value"
            }
            org.slf4j.LoggerFactory.getLogger("lumina-pipeline").info("{} spec {} executable {}: {}", shaderResource, specValue, executable, text)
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
            createInfo.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
            createInfo.maxLod(VK10.VK_LOD_CLAMP_NONE)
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
        if (bindingSource == null) VK10.vkDestroySampler(device, sampler, null)
        if (bindingSource == null) VK10.vkDestroyDescriptorPool(device, descriptorPool, null)
        pipelines.values.forEach { VK10.vkDestroyPipeline(device, it, null) }
        VK10.vkDestroyPipelineLayout(device, pipelineLayout, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null)
        VK10.vkDestroyShaderModule(device, shaderModule, null)
    }

    companion object {
        const val SETTINGS_RING = 8
        const val SETTINGS_SIZE = 480
    }
}

fun requireBinding(view: GpuTextureView?): ImageBinding =
    imageBindingOf(view) ?: error("Vulkan image binding required for hardware ray tracing")

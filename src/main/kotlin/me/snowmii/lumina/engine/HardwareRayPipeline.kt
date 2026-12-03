package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.vk.BufferSlice
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import me.snowmii.lumina.vk.imageBindingOf
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo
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

internal val PIPELINE_STATS = java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")

data class StorageBufferBinding(val handle: Long, val offset: Long = 0L, val size: Long = VK10.VK_WHOLE_SIZE)

internal class HardwareRayPipeline(
    private val context: VulkanContext,
    val shaderResource: String,
    private val descriptorCount: Int,
    private val tlasBinding: Int,
    private val geometryTableBinding: Int,
    private val extraStorageBufferBindings: Set<Int>,
    private val extraStorageImageBindings: Set<Int> = PathTraceLayout.STORAGE_IMAGE_BINDINGS,
    private val omittedBindings: Set<Int> = emptySet(),
    private val bindingSource: HardwareRayPipeline? = null,
    private val textureArray: TracerTextureArray? = null,
) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()
    private var shaderModule: Long
    private val descriptorSetLayout: Long
    private val pipelineLayout: Long
    private val pipelineCache: Long
    private val pipelines = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private var pipeline = 0L
    private val sampler: Long
    private var settings: BufferSlice? = null
    private val reusableBindings = FrameBindings()
    private var frameBindings: FrameBindings? = null
    private var descriptorsDirty = true
    internal var bindingsVersion = 0L
        private set
    private var lastBoundCommandBuffer = 0L
    private var lastPushedSettings: BufferSlice? = null
    private val pushConstantScratch = MemoryUtil.memAllocInt(1)
    private val pushConstantAddress = MemoryUtil.memAddress(pushConstantScratch)
    private val storageBufferBindings = buildSet {
        if (geometryTableBinding >= 0) add(geometryTableBinding)
        addAll(extraStorageBufferBindings)
    }
    private val presentBindings = (0..<descriptorCount).filter { it !in omittedBindings }
    private val textureSamplerBinding = if (textureArray != null) PathTraceLayout.TEXTURE_SAMPLER_BINDING else -1
    private val bindingTypes = presentBindings.map { binding ->
        when (binding) {
            0 -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
            4 -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            textureSamplerBinding -> VK10.VK_DESCRIPTOR_TYPE_SAMPLER
            tlasBinding -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
            in storageBufferBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            in extraStorageImageBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            else -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        }
    }
    private val textureSlotCount = presentBindings.indices.count {
        presentBindings[it] >= 5 && bindingTypes[it] == VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
    }

    init {
        require(extraStorageBufferBindings.none { it < 5 || it >= descriptorCount || it == tlasBinding || it == geometryTableBinding })
        require(omittedBindings.none { it == 0 || it == 4 || it == tlasBinding || it in storageBufferBindings || it in extraStorageImageBindings })
        require(presentBindings.size <= context.maxPushDescriptors) {
            "$shaderResource needs ${presentBindings.size} push descriptors, device allows ${context.maxPushDescriptors}"
        }
        shaderModule = createShaderModule(spirvBuffer(classpathSpirv()))
        if (bindingSource != null) {
            require(bindingSource.bindingSource == null) { "binding source must own its bindings" }
            require(bindingSource.presentBindings == presentBindings && bindingSource.bindingTypes == bindingTypes) {
                "$shaderResource layout differs from ${bindingSource.shaderResource}"
            }
            descriptorSetLayout = bindingSource.descriptorSetLayout
            pipelineLayout = bindingSource.pipelineLayout
            pipelineCache = bindingSource.pipelineCache
            pipeline = createComputePipeline(shaderModule, pipelineLayout, 0).also { pipelines[0] = it }
            sampler = VK10.VK_NULL_HANDLE
        } else {
            val layoutBindings = VkDescriptorSetLayoutBinding.calloc(presentBindings.size)
            try {
                for ((index, binding) in presentBindings.withIndex()) {
                    layoutBindings[index].binding(binding).descriptorType(bindingTypes[index])
                        .descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
                }
                descriptorSetLayout = createDescriptorSetLayout(layoutBindings)
                pipelineLayout = createPipelineLayout(descriptorSetLayout)
                pipelineCache = createPipelineCache()
                pipeline = createComputePipeline(shaderModule, pipelineLayout, 0).also { pipelines[0] = it }
            } finally {
                layoutBindings.free()
            }
            sampler = createSampler()
        }
    }

    fun writeSettings(data: ByteBuffer) {
        require(data.remaining() == SETTINGS_SIZE) { "settings must be $SETTINGS_SIZE bytes, got ${data.remaining()}" }
        settings = context.uploadTransient(data, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM)
        descriptorsDirty = true
        bindingsVersion++
        lastBoundCommandBuffer = 0L
    }

    fun useSettingsOf(source: HardwareRayPipeline) {
        settings = checkNotNull(source.settings) { "source settings must be uploaded before sharing" }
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
        check(bindingSource == null) { "$shaderResource binds the descriptors of ${bindingSource?.shaderResource}" }
        check(extraTextures.size == textureSlotCount) { "expected $textureSlotCount textures, got ${extraTextures.size}" }
        check(extraStorageBuffers.keys == extraStorageBufferBindings) {
            "expected storage buffers $extraStorageBufferBindings, got ${extraStorageBuffers.keys}"
        }
        check(extraStorageImages.keys == extraStorageImageBindings) { "storage image bindings do not match pipeline" }
        reusableBindings.update(
            albedo, normal, output, tlas, geometryTable, geometryTableOffset, geometryTableSize,
            extraTextures, extraStorageBuffers, extraStorageImages,
        )
        frameBindings = reusableBindings
        descriptorsDirty = true
        bindingsVersion++
        lastBoundCommandBuffer = 0L
    }

    private class FrameBindings {
        var albedo: ImageBinding? = null
        var normal: ImageBinding? = null
        lateinit var output: ImageBinding
        var tlas: Long = 0L
        var geometryTable: Long = 0L
        var geometryTableOffset: Long = 0L
        var geometryTableSize: Long = 0L
        val extraTextures = ArrayList<ImageBinding>()
        val extraStorageBuffers = Int2ObjectOpenHashMap<StorageBufferBinding>()
        val extraStorageImages = Int2ObjectOpenHashMap<ImageBinding>()

        fun update(
            albedo: ImageBinding?,
            normal: ImageBinding?,
            output: ImageBinding,
            tlas: Long,
            geometryTable: Long,
            geometryTableOffset: Long,
            geometryTableSize: Long,
            textures: List<ImageBinding>,
            storageBuffers: Map<Int, StorageBufferBinding>,
            storageImages: Map<Int, ImageBinding>,
        ) {
            this.albedo = albedo
            this.normal = normal
            this.output = output
            this.tlas = tlas
            this.geometryTable = geometryTable
            this.geometryTableOffset = geometryTableOffset
            this.geometryTableSize = geometryTableSize
            extraTextures.clear()
            extraTextures.addAll(textures)
            extraStorageBuffers.clear()
            extraStorageBuffers.putAll(storageBuffers)
            extraStorageImages.clear()
            extraStorageImages.putAll(storageImages)
        }
    }

    private fun writeStorageBuffer(
        stack: MemoryStack,
        write: VkWriteDescriptorSet,
        binding: Int,
        buffer: Long,
        offset: Long = 0L,
        range: Long = VK10.VK_WHOLE_SIZE,
    ) {
        val info = VkDescriptorBufferInfo.calloc(1, stack)
        info.get(0).buffer(buffer).offset(offset).range(range)
        write.sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        write.dstBinding(binding)
        write.descriptorCount(1)
        write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
        write.pBufferInfo(info)
    }

    private fun writeAccelerationStructure(
        stack: MemoryStack,
        write: VkWriteDescriptorSet,
        binding: Int,
        tlas: Long,
    ) {
        val asInfo = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
        asInfo.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR)
        asInfo.pAccelerationStructures(stack.longs(tlas))
        write.sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        write.dstBinding(binding)
        write.descriptorCount(1)
        write.descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
        write.pNext(asInfo.address())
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
        val owner = bindingSource ?: this
        val cmdAddress = commandBuffer.address()
        if (owner.descriptorsDirty || owner.lastBoundCommandBuffer != cmdAddress || settings != owner.lastPushedSettings) {
            pushFrameDescriptors(commandBuffer, owner)
            owner.descriptorsDirty = false
            owner.lastBoundCommandBuffer = cmdAddress
            owner.lastPushedSettings = settings
        }
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
        pushConstantScratch.put(0, phase)
        VK10.nvkCmdPushConstants(commandBuffer, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, Int.SIZE_BYTES, pushConstantAddress)
    }

    internal fun pushDescriptorsTo(commandBuffer: VkCommandBuffer, bindPoint: Int, targetPipelineLayout: Long) {
        pushFrameDescriptors(commandBuffer, bindingSource ?: this, bindPoint, targetPipelineLayout)
    }

    private fun pushFrameDescriptors(
        commandBuffer: VkCommandBuffer,
        owner: HardwareRayPipeline,
        bindPoint: Int = VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
        targetPipelineLayout: Long = pipelineLayout,
    ) {
        val bindings = checkNotNull(owner.frameBindings) { "${owner.shaderResource} frame bindings were never updated" }
        MemoryStack.stackPush().use { stack ->
            val writes = VkWriteDescriptorSet.calloc(presentBindings.size, stack)
            settings?.let { writeUniformBuffer(stack, writes.get(), it) }
            if (1 !in omittedBindings) writeCombinedImage(stack, writes.get(), 1, requireNotNull(bindings.albedo).view, owner.sampler)
            if (2 !in omittedBindings) writeCombinedImage(stack, writes.get(), 2, requireNotNull(bindings.normal).view, owner.sampler)
            writeStorageImage(stack, writes.get(), 4, bindings.output.view)
            var texIndex = 0
            for (binding in 5..<descriptorCount) {
                when (binding) {
                    in omittedBindings -> Unit
                    textureSamplerBinding -> writeSampler(stack, writes.get(), binding, owner.sampler)
                    tlasBinding -> writeAccelerationStructure(stack, writes.get(), binding, bindings.tlas)
                    geometryTableBinding -> writeStorageBuffer(stack, writes.get(), binding,
                        bindings.geometryTable, bindings.geometryTableOffset, bindings.geometryTableSize)
                    in extraStorageBufferBindings -> bindings.extraStorageBuffers.getValue(binding).let { buffer ->
                        writeStorageBuffer(stack, writes.get(), binding, buffer.handle, buffer.offset, buffer.size)
                    }
                    in extraStorageImageBindings ->
                        writeStorageImage(stack, writes.get(), binding, bindings.extraStorageImages.getValue(binding).view)
                    else -> writeCombinedImage(stack, writes.get(), binding, bindings.extraTextures[texIndex++].view, owner.sampler)
                }
            }
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(
                commandBuffer, bindPoint, targetPipelineLayout, 0, writes.flip(),
            )
            textureArray?.let {
                VK10.vkCmdBindDescriptorSets(commandBuffer, bindPoint,
                    targetPipelineLayout, 1, stack.longs(it.set), null)
            }
        }
    }

    private fun writeUniformBuffer(stack: MemoryStack, write: VkWriteDescriptorSet, settings: BufferSlice) {
        val info = VkDescriptorBufferInfo.calloc(1, stack)
        info.get(0).buffer(settings.buffer).offset(settings.offset).range(settings.size)
        write.sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstBinding(0).descriptorCount(1)
            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(info)
    }

    private fun writeCombinedImage(
        stack: MemoryStack,
        write: VkWriteDescriptorSet,
        binding: Int,
        view: Long,
        sampler: Long,
    ) {
        val info = VkDescriptorImageInfo.calloc(1, stack)
        info.get(0).sampler(sampler).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
        write.sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        write.dstBinding(binding)
        write.descriptorCount(1)
        write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
        write.pImageInfo(info)
    }

    private fun writeSampler(stack: MemoryStack, write: VkWriteDescriptorSet, binding: Int, sampler: Long) {
        val info = VkDescriptorImageInfo.calloc(1, stack).sampler(sampler)
        write.sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstBinding(binding).descriptorCount(1)
            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).pImageInfo(info)
    }

    private fun writeStorageImage(
        stack: MemoryStack,
        write: VkWriteDescriptorSet,
        binding: Int,
        view: Long,
    ) {
        val info = VkDescriptorImageInfo.calloc(1, stack)
        info.get(0).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
        write.sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
        write.dstBinding(binding)
        write.descriptorCount(1)
        write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
        write.pImageInfo(info)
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
            createInfo.flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
            createInfo.pBindings(bindings)
            VulkanMemory.checkVk(VK10.vkCreateDescriptorSetLayout(device, createInfo, null, handle), "vkCreateDescriptorSetLayout")
            handle.get(0)
        } finally {
            createInfo.free()
            MemoryUtil.memFree(handle)
        }
    }

    private fun createPipelineCache(): Long = MemoryStack.stackPush().use { stack ->
        val createInfo = VkPipelineCacheCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreatePipelineCache(device, createInfo, null, handle), "vkCreatePipelineCache")
        handle[0]
    }

    private fun createPipelineLayout(setLayout: Long): Long = MemoryStack.stackPush().use { stack ->
        val setLayouts = textureArray?.let { stack.longs(setLayout, it.layout) } ?: stack.longs(setLayout)
        val range = org.lwjgl.vulkan.VkPushConstantRange.calloc(1, stack)
        range[0].stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(4)
        val createInfo = VkPipelineLayoutCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
            .pSetLayouts(setLayouts)
            .pPushConstantRanges(range)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreatePipelineLayout(device, createInfo, null, handle), "vkCreatePipelineLayout")
        handle[0]
    }

    var specialization: Int = 0
        set(value) {
            field = value
            pipeline = compile(value)
        }

    fun isCompiled(spec: Int): Boolean = pipelines.containsKey(spec)

    /** Thread-safe: concurrent callers for one spec wait for a single build. */
    fun compile(spec: Int): Long =
        pipelines.computeIfAbsent(spec) { createComputePipeline(shaderModule, pipelineLayout, it) }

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
            VulkanMemory.checkVk(VK10.vkCreateComputePipelines(device, pipelineCache, createInfo, null, handle), "vkCreateComputePipelines")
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
        MemoryUtil.memFree(pushConstantScratch)
        pipelines.values.forEach { VK10.vkDestroyPipeline(device, it, null) }
        if (bindingSource == null) {
            VK10.vkDestroySampler(device, sampler, null)
            VK10.vkDestroyPipelineCache(device, pipelineCache, null)
            VK10.vkDestroyPipelineLayout(device, pipelineLayout, null)
            VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null)
        }
        VK10.vkDestroyShaderModule(device, shaderModule, null)
    }

    companion object {
        const val SETTINGS_SIZE = 400
    }
}

fun requireBinding(view: GpuTextureView?): ImageBinding =
    imageBindingOf(view) ?: error("Vulkan image binding required for hardware ray tracing")

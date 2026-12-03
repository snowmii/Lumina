package me.snowmii.lumina.engine

import me.snowmii.lumina.engine.gi.BOUNCE_NEE_MODE
import me.snowmii.lumina.engine.gi.MULTI_SAMPLE_MODE
import me.snowmii.lumina.engine.gi.NEE_AT_MODE
import me.snowmii.lumina.engine.gi.NO_BOUNCES_MODE
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.engine.gi.RR_GUIDES_MODE
import me.snowmii.lumina.engine.gi.SHARC_MODE
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelinePropertiesKHR
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import org.lwjgl.vulkan.VkStridedDeviceAddressRegionKHR

internal class HardwareRayTracingPipeline(
    private val context: VulkanContext,
    private val bindingSource: HardwareRayPipeline,
    private val textureArray: TracerTextureArray,
) : AutoCloseable {
    enum class RayGen(val resource: String, val ser: Boolean, val specializationMask: Int) {
        INDIRECT("assets/lumina/shaders/path_indirect_rgen.spv", false, INDIRECT_SPEC_MASK),
        INDIRECT_SER("assets/lumina/shaders/path_indirect_ser_rgen.spv", true, INDIRECT_SPEC_MASK),
        REFLECTION("assets/lumina/shaders/path_reflection_rgen.spv", false, REFLECTION_SPEC_MASK),
        REFLECTION_SER("assets/lumina/shaders/path_reflection_ser_rgen.spv", true, REFLECTION_SPEC_MASK),
        REFLECTION_GUIDE("assets/lumina/shaders/path_reflection_guide_rgen.spv", false, 0),
    }

    val rayGenVariants: List<RayGen> = RayGen.entries.filter { !it.ser || context.rayTracingSerEnabled }

    private data class Key(val stage: RayGen, val specValue: Int)

    private class CompiledPipeline(
        val pipeline: Long,
        val sbt: DeviceBuffer,
        val rayGenAddress: Long,
        val rayGenSize: Long,
    )

    private val device: VkDevice = context.requireVkDevice()
    private val handleSize: Int
    internal val maxDispatchWidth: Long
    private val handleAlignment: Int
    private val baseAlignment: Int
    private val descriptorSetLayout: Long
    private val pipelineLayout: Long
    private val pipelineCache: Long
    private val modules = HashMap<RayGen, Long>()
    private val compiledPipelines = java.util.concurrent.ConcurrentHashMap<Key, CompiledPipeline>()
    private val pushConstantScratch = MemoryUtil.memAllocInt(1)
    private val pushConstantAddress = MemoryUtil.memAddress(pushConstantScratch)
    private var lastBoundCommandBuffer = 0L
    private var lastBindingsVersion = -1L

    init {
        MemoryStack.stackPush().use { stack ->
            val rtProps = VkPhysicalDeviceRayTracingPipelinePropertiesKHR.calloc(stack)
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_PROPERTIES_KHR)
            val props = VkPhysicalDeviceProperties2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                .pNext(rtProps.address())
            VK11.vkGetPhysicalDeviceProperties2(context.requireVkPhysicalDevice(), props)
            handleSize = rtProps.shaderGroupHandleSize()
            handleAlignment = rtProps.shaderGroupHandleAlignment()
            baseAlignment = rtProps.shaderGroupBaseAlignment()
            val limits = props.properties().limits()
            maxDispatchWidth = minOf(
                Integer.toUnsignedLong(rtProps.maxRayDispatchInvocationCount()),
                Integer.toUnsignedLong(limits.maxComputeWorkGroupCount(0)) *
                    Integer.toUnsignedLong(limits.maxComputeWorkGroupSize(0)),
            )
            val cacheInfo = VkPipelineCacheCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO)
            val cacheHandle = stack.mallocLong(1)
            VulkanMemory.checkVk(VK10.vkCreatePipelineCache(device, cacheInfo, null, cacheHandle), "vkCreatePipelineCache")
            pipelineCache = cacheHandle[0]
        }
        descriptorSetLayout = createDescriptorSetLayout()
        pipelineLayout = createPipelineLayout(descriptorSetLayout)
        try {
            rayGenVariants.forEach { stage ->
                modules[stage] = createShaderModule(classpathSpirv(stage.resource))
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun isCompiled(stage: RayGen, spec: Int): Boolean =
        stage !in modules || compiledPipelines.containsKey(Key(stage, spec and stage.specializationMask))

    /** Thread-safe: concurrent callers for one key wait for a single build. */
    fun compile(stage: RayGen, spec: Int) {
        compiledFor(stage, spec and stage.specializationMask)
    }

    fun reloadSpirv(stage: RayGen, bytes: ByteArray) {
        val module = createShaderModule(bytes)
        val keys = compiledPipelines.keys.filter { it.stage == stage }
        val rebuilt = HashMap<Key, CompiledPipeline>(keys.size)
        val previousModule = modules.getValue(stage)
        modules[stage] = module
        try {
            for (key in keys) rebuilt[key] = buildPipeline(stage, key.specValue)
        } catch (failure: Throwable) {
            modules[stage] = previousModule
            rebuilt.values.forEach {
                VK10.vkDestroyPipeline(device, it.pipeline, null)
                it.sbt.close()
            }
            VK10.vkDestroyShaderModule(device, module, null)
            throw failure
        }
        val retiredPipelines = keys.mapNotNull { compiledPipelines.remove(it) }
        compiledPipelines.putAll(rebuilt)
        context.retire(context.lastSubmittedToken()) {
            retiredPipelines.forEach {
                VK10.vkDestroyPipeline(device, it.pipeline, null)
                it.sbt.close()
            }
            VK10.vkDestroyShaderModule(device, previousModule, null)
        }
    }

    fun traceIndirect(
        commandBuffer: VkCommandBuffer,
        stage: RayGen,
        specValue: Int,
        indirectDeviceAddress: Long,
        phase: Int,
    ) {
        val compiled = compiledFor(stage, specValue and stage.specializationMask)
        val cmdAddress = commandBuffer.address()
        val version = bindingSource.bindingsVersion
        if (lastBoundCommandBuffer != cmdAddress || lastBindingsVersion != version) {
            bindingSource.pushDescriptorsTo(
                commandBuffer,
                KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR,
                pipelineLayout,
            )
            lastBoundCommandBuffer = cmdAddress
            lastBindingsVersion = version
        }
        VK10.vkCmdBindPipeline(
            commandBuffer,
            KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR,
            compiled.pipeline,
        )
        pushConstantScratch.put(0, phase)
        VK10.nvkCmdPushConstants(
            commandBuffer,
            pipelineLayout,
            KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR,
            0,
            Int.SIZE_BYTES,
            pushConstantAddress,
        )
        MemoryStack.stackPush().use { stack ->
            val rayGen = VkStridedDeviceAddressRegionKHR.calloc(stack)
                .deviceAddress(compiled.rayGenAddress)
                .stride(compiled.rayGenSize)
                .size(compiled.rayGenSize)
            val empty = VkStridedDeviceAddressRegionKHR.calloc(stack)
            KHRRayTracingPipeline.vkCmdTraceRaysIndirectKHR(
                commandBuffer, rayGen, empty, empty, empty, indirectDeviceAddress,
            )
        }
    }

    private fun compiledFor(stage: RayGen, specValue: Int): CompiledPipeline =
        compiledPipelines.computeIfAbsent(Key(stage, specValue)) { buildPipeline(stage, specValue) }

    private fun buildPipeline(stage: RayGen, specValue: Int): CompiledPipeline =
        MemoryStack.stackPush().use { stack ->
            val specEntry = VkSpecializationMapEntry.calloc(1, stack).constantID(0).offset(0).size(4)
            val specInfo = VkSpecializationInfo.calloc(stack)
                .pMapEntries(specEntry)
                .pData(stack.malloc(4).putInt(0, specValue))

            val stages = VkPipelineShaderStageCreateInfo.calloc(1, stack)
            stages[0]
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                .module(modules.getValue(stage))
                .pName(stack.ASCII("main"))
                .pSpecializationInfo(specInfo)

            val groups = VkRayTracingShaderGroupCreateInfoKHR.calloc(1, stack)
            groups[0]
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR)
                .type(KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                .generalShader(0)
                .closestHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                .anyHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                .intersectionShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)

            val createInfo = VkRayTracingPipelineCreateInfoKHR.calloc(1, stack)
            createInfo[0]
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_PIPELINE_CREATE_INFO_KHR)
                .pStages(stages)
                .pGroups(groups)
                .maxPipelineRayRecursionDepth(0)
                .layout(pipelineLayout)
            if (PIPELINE_STATS) {
                createInfo[0].flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
            }

            val handle = stack.mallocLong(1)
            VulkanMemory.checkVk(
                KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR(device, 0L, pipelineCache, createInfo, null, handle),
                "vkCreateRayTracingPipelinesKHR",
            )
            val pipeline = handle[0]

            val rayGenBlock = alignUp(alignUp(handleSize.toLong(), handleAlignment.toLong()), baseAlignment.toLong())
            val sbt = try {
                DeviceBuffer.createHostVisible(
                    device,
                    rayGenBlock + baseAlignment,
                    KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR,
                    deviceAddress = true,
                )
            } catch (failure: Throwable) {
                VK10.vkDestroyPipeline(device, pipeline, null)
                throw failure
            }

            val handles = stack.malloc(handleSize)
            VulkanMemory.checkVk(
                KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR(device, pipeline, 0, 1, handles),
                "vkGetRayTracingShaderGroupHandlesKHR",
            )

            val rawAddress = sbt.deviceAddress(device)
            val alignedAddress = alignUp(rawAddress, baseAlignment.toLong())
            val dst = sbt.mappedAddress() + (alignedAddress - rawAddress)
            MemoryUtil.memSet(dst, 0, rayGenBlock)
            MemoryUtil.memCopy(MemoryUtil.memAddress(handles), dst, handleSize.toLong())

            CompiledPipeline(pipeline, sbt, alignedAddress, rayGenBlock)
        }

    private fun createDescriptorSetLayout(): Long = MemoryStack.stackPush().use { stack ->
        val present = (0 until PathTraceLayout.DESCRIPTOR_COUNT).filter { it !in PathTraceLayout.OMITTED_BINDINGS }
        val bindings = VkDescriptorSetLayoutBinding.calloc(present.size, stack)
        for ((index, binding) in present.withIndex()) {
            val type = when (binding) {
                0 -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                4 -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                PathTraceLayout.TEXTURE_SAMPLER_BINDING -> VK10.VK_DESCRIPTOR_TYPE_SAMPLER
                5 -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
                7, in PathTraceLayout.STORAGE_BINDINGS -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                in PathTraceLayout.STORAGE_IMAGE_BINDINGS -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                else -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
            }
            bindings[index].binding(binding).descriptorType(type).descriptorCount(1)
                .stageFlags(KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
        }
        val createInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
            .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
            .pBindings(bindings)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateDescriptorSetLayout(device, createInfo, null, handle), "vkCreateDescriptorSetLayout")
        handle[0]
    }

    private fun createPipelineLayout(setLayout: Long): Long = MemoryStack.stackPush().use { stack ->
        val range = VkPushConstantRange.calloc(1, stack)
            .stageFlags(KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR).offset(0).size(4)
        val createInfo = VkPipelineLayoutCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
            .pSetLayouts(stack.longs(setLayout, textureArray.layout))
            .pPushConstantRanges(range)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreatePipelineLayout(device, createInfo, null, handle), "vkCreatePipelineLayout")
        handle[0]
    }

    private fun classpathSpirv(resource: String): ByteArray {
        val stream = javaClass.classLoader.getResourceAsStream(resource) ?: error("Missing $resource")
        return stream.use { it.readAllBytes() }
    }

    private fun createShaderModule(bytes: ByteArray): Long {
        val spirv = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        return MemoryStack.stackPush().use { stack ->
            try {
                val createInfo = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                    .pCode(spirv)
                val handle = stack.mallocLong(1)
                VulkanMemory.checkVk(VK10.vkCreateShaderModule(device, createInfo, null, handle), "vkCreateShaderModule")
                handle[0]
            } finally {
                MemoryUtil.memFree(spirv)
            }
        }
    }

    override fun close() {
        MemoryUtil.memFree(pushConstantScratch)
        compiledPipelines.values.forEach {
            VK10.vkDestroyPipeline(device, it.pipeline, null)
            it.sbt.close()
        }
        compiledPipelines.clear()
        modules.values.forEach { VK10.vkDestroyShaderModule(device, it, null) }
        modules.clear()
        if (pipelineLayout != 0L) VK10.vkDestroyPipelineLayout(device, pipelineLayout, null)
        if (descriptorSetLayout != 0L) VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null)
        if (pipelineCache != 0L) VK10.vkDestroyPipelineCache(device, pipelineCache, null)
    }

    private companion object {
        const val INDIRECT_SPEC_MASK = NEE_AT_MODE or NO_BOUNCES_MODE or BOUNCE_NEE_MODE or SHARC_MODE
        const val REFLECTION_SPEC_MASK = INDIRECT_SPEC_MASK or RR_GUIDES_MODE or MULTI_SAMPLE_MODE

        fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) / alignment * alignment
    }
}

package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.bufferBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.withStack
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkCopyDescriptorSet
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutBindingFlagsCreateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkDescriptorSetVariableDescriptorCountAllocateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDeviceDescriptorIndexingProperties
import org.lwjgl.vulkan.VkPhysicalDeviceMaintenance3Properties
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelinePropertiesKHR
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR
import org.lwjgl.vulkan.VkPipelineInfoKHR
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR
import org.lwjgl.vulkan.VkSamplerCreateInfo
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import org.lwjgl.vulkan.VkStridedDeviceAddressRegionKHR
import org.lwjgl.vulkan.VkWriteDescriptorSet
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

val PIPELINE_STATS = java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")
private val logger = LoggerFactory.getLogger("lumina-pipeline")

fun readShader(resource: String): ByteArray =
    (VulkanContext::class.java.classLoader.getResourceAsStream(resource)
        ?: error("Missing $resource")).use { it.readAllBytes() }

private class ShaderModule(private val device: VkDevice, spirv: ByteArray) : AutoCloseable {
    val handle: Long = withStack { s ->
        val info = VkShaderModuleCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
            .pCode(ByteBuffer.allocateDirect(spirv.size).put(spirv).flip())
        s.mallocLong(1)
            .also { VulkanMemory.checkVk(VK10.vkCreateShaderModule(device, info, null, it), "vkCreateShaderModule") }[0]
    }

    override fun close() = VK10.vkDestroyShaderModule(device, handle, null)
}

fun VulkanContext.createSampler(
    filter: Int,
    mipmapMode: Int = VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST,
    addressMode: Int = VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
    maxLod: Float = 0f,
    addressModeW: Int = VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
): Long = withStack { s ->
    val info = VkSamplerCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
        .magFilter(filter).minFilter(filter).mipmapMode(mipmapMode).maxLod(maxLod)
        .addressModeU(addressMode).addressModeV(addressMode).addressModeW(addressModeW)
    s.mallocLong(1).also { VulkanMemory.checkVk(VK10.vkCreateSampler(vkDevice, info, null, it), "vkCreateSampler") }[0]
}

private fun VulkanContext.createPipelineLayout(stage: Int, pushBytes: Int, vararg setLayouts: Long): Long = withStack { s ->
    val info = VkPipelineLayoutCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
    if (pushBytes > 0) info.pPushConstantRanges(VkPushConstantRange.calloc(1, s).stageFlags(stage).offset(0).size(pushBytes))
    if (setLayouts.isNotEmpty()) info.pSetLayouts(s.longs(*setLayouts))
    s.mallocLong(1)
        .also { VulkanMemory.checkVk(VK10.vkCreatePipelineLayout(vkDevice, info, null, it), "vkCreatePipelineLayout") }[0]
}

private fun VkWriteDescriptorSet.header(binding: Int, type: Int) =
    sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstBinding(binding).descriptorCount(1).descriptorType(type)

fun VkWriteDescriptorSet.uniformBuffer(stack: MemoryStack, binding: Int, buffer: Long, offset: Long, size: Long) =
    header(binding, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(
        VkDescriptorBufferInfo.calloc(1, stack).also { it[0].buffer(buffer).offset(offset).range(size) },
    )

fun VkWriteDescriptorSet.storageBuffer(stack: MemoryStack, binding: Int, buffer: Long, offset: Long, size: Long) =
    header(binding, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(
        VkDescriptorBufferInfo.calloc(1, stack).also { it[0].buffer(buffer).offset(offset).range(size) },
    )

fun VkWriteDescriptorSet.combinedImage(stack: MemoryStack, binding: Int, view: Long, sampler: Long) =
    header(binding, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(
        VkDescriptorImageInfo.calloc(1, stack)
            .also { it[0].sampler(sampler).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL) },
    )

fun VkWriteDescriptorSet.storageImage(stack: MemoryStack, binding: Int, view: Long) =
    header(binding, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(
        VkDescriptorImageInfo.calloc(1, stack).also { it[0].imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL) },
    )

fun VkWriteDescriptorSet.sampler(stack: MemoryStack, binding: Int, sampler: Long) =
    header(binding, VK10.VK_DESCRIPTOR_TYPE_SAMPLER).pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(sampler))

fun VkWriteDescriptorSet.accelerationStructure(stack: MemoryStack, binding: Int, handle: Long) =
    header(binding, KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).pNext(
        VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
            .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR)
            .pAccelerationStructures(stack.longs(handle)).address(),
    )

class PushLayout(
    context: VulkanContext, val stage: Int, bindings: List<Int>, types: List<Int>,
    val pushBytes: Int = 0, extraSetLayout: Long = VK10.VK_NULL_HANDLE, withCache: Boolean = false,
) : AutoCloseable {
    private val device = context.vkDevice
    private val descriptorLayout: Long = withStack { s ->
        val entries = VkDescriptorSetLayoutBinding.calloc(bindings.size, s)
        bindings.forEachIndexed { i, b -> entries[i].binding(b).descriptorType(types[i]).descriptorCount(1).stageFlags(stage) }
        val info = VkDescriptorSetLayoutCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
            .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(entries)
        s.mallocLong(1).also {
            VulkanMemory.checkVk(
                VK10.vkCreateDescriptorSetLayout(device, info, null, it),
                "vkCreateDescriptorSetLayout",
            )
        }[0]
    }
    val handle: Long
    val cache: Long

    init {
        var layout = VK10.VK_NULL_HANDLE
        var createdCache = VK10.VK_NULL_HANDLE
        try {
            layout = if (extraSetLayout != VK10.VK_NULL_HANDLE) context.createPipelineLayout(
                stage,
                pushBytes,
                descriptorLayout,
                extraSetLayout,
            ) else context.createPipelineLayout(stage, pushBytes, descriptorLayout)
            if (withCache) createdCache = withStack { s ->
                s.mallocLong(1).also {
                    VulkanMemory.checkVk(
                        VK10.vkCreatePipelineCache(
                            device,
                            VkPipelineCacheCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO),
                            null,
                            it,
                        ),
                        "vkCreatePipelineCache",
                    )
                }[0]
            }
        } catch (t: Throwable) {
            if (createdCache != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineCache(device, createdCache, null)
            if (layout != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineLayout(device, layout, null)
            VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
            throw t
        }
        handle = layout; cache = createdCache
    }

    inline fun pushDescriptors(
        commandBuffer: VkCommandBuffer,
        bindPoint: Int,
        count: Int,
        extraSet: Long = VK10.VK_NULL_HANDLE,
        write: (MemoryStack, VkWriteDescriptorSet.Buffer) -> Unit,
    ) =
        MemoryStack.stackPush().use { s ->
            val writes = VkWriteDescriptorSet.calloc(count, s)
            write(s, writes)
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(commandBuffer, bindPoint, handle, 0, writes.flip())
            if (extraSet != VK10.VK_NULL_HANDLE) VK10.vkCmdBindDescriptorSets(
                commandBuffer,
                bindPoint,
                handle,
                1,
                s.longs(extraSet),
                null,
            )
        }

    fun pushConstants(commandBuffer: VkCommandBuffer, data: ByteBuffer) {
        require(data.isDirect); VK10.vkCmdPushConstants(commandBuffer, handle, stage, 0, data)
    }

    fun pushInt(commandBuffer: VkCommandBuffer, value: Int) =
        withStack { VK10.vkCmdPushConstants(commandBuffer, handle, stage, 0, it.ints(value)) }

    override fun close() {
        if (cache != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineCache(device, cache, null)
        VK10.vkDestroyPipelineLayout(device, handle, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorLayout, null)
    }
}

fun VkCommandBuffer.pushComputeConstants(layout: Long, data: ByteBuffer) {
    require(data.isDirect); VK10.vkCmdPushConstants(this, layout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, data)
}

sealed class ShaderPipeline<P : Any>(
    protected val context: VulkanContext,
    val shaderResource: String,
    val layout: Long,
    protected val cache: Long,
    private val specMask: Int,
) : AutoCloseable {
    protected val device: VkDevice = context.vkDevice
    private var module = ShaderModule(device, readShader(shaderResource))
    private val variants = ConcurrentHashMap<Int, P>()

    protected abstract fun build(shaderHandle: Long, specValue: Int): P
    protected abstract fun destroy(program: P)
    fun isCompiled(spec: Int): Boolean = variants.containsKey(spec and specMask)
    fun compile(spec: Int): P = variants.computeIfAbsent(spec and specMask) { build(module.handle, it) }

    fun reload(spirv: ByteArray) {
        val next = ShaderModule(device, spirv)
        val specs = variants.keys.toList()
        val rebuilt = HashMap<Int, P>(specs.size)
        try {
            specs.forEach { rebuilt[it] = build(next.handle, it) }
        } catch (t: Throwable) {
            rebuilt.values.forEach(::destroy); next.close(); throw t
        }
        val oldMod = module
        val oldProgs = specs.mapNotNull(variants::remove)
        module = next; variants.putAll(rebuilt)
        context.retire(context.lastSubmittedToken()) { oldProgs.forEach(::destroy); oldMod.close() }
    }

    protected fun specStage(
        s: MemoryStack,
        out: VkPipelineShaderStageCreateInfo,
        stage: Int,
        module: Long,
        specValue: Int,
    ): VkPipelineShaderStageCreateInfo =
        out.sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO).stage(stage).module(module).pName(s.UTF8("main"))
            .pSpecializationInfo(
                VkSpecializationInfo.calloc(s)
                    .pMapEntries(VkSpecializationMapEntry.calloc(1, s).constantID(0).offset(0).size(4L))
                    .pData(s.malloc(4).putInt(0, specValue)),
            )

    protected fun logStats(pipeline: Long, specValue: Int) = withStack { s ->
        val count = s.mallocInt(1)
        KHRPipelineExecutableProperties.vkGetPipelineExecutablePropertiesKHR(
            device,
            VkPipelineInfoKHR.calloc(s).sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_INFO_KHR)
                .pipeline(pipeline),
            count,
            null,
        )
        for (i in 0..<count[0]) {
            val exec = VkPipelineExecutableInfoKHR.calloc(s)
                .sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_INFO_KHR).pipeline(pipeline)
                .executableIndex(i)
            val sc = s.mallocInt(1)
            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, sc, null)
            val stats = VkPipelineExecutableStatisticKHR.calloc(sc[0], s)
                .onEach { it.sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_STATISTIC_KHR) }
            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, sc, stats)
            logger.info(
                "{} spec {} exec {}: {}", shaderResource, specValue, i,
                stats.joinToString(", ") { st ->
                    val v = when (st.format()) {
                        KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR -> st.value().b32()
                        KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR -> st.value().i64()
                        KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR -> st.value().u64()
                        else -> st.value().f64()
                    }
                    "${st.nameString()}=$v"
                },
            )
        }
    }

    override fun close() {
        variants.values.forEach(::destroy); variants.clear(); module.close()
    }
}

class ComputePipeline private constructor(
    context: VulkanContext, name: String, layout: Long, cache: Long, private val ownsLayout: Boolean,
) : ShaderPipeline<Long>(context, name, layout, cache, -1) {
    constructor(context: VulkanContext, name: String, layout: Long, cache: Long) : this(context, name, layout, cache, false)

    init {
        try {
            compile(0)
        } catch (t: Throwable) {
            close(); throw t
        }
    }

    fun bind(commandBuffer: VkCommandBuffer, spec: Int = 0) =
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, compile(spec))

    override fun build(shaderHandle: Long, specValue: Int): Long = withStack { s ->
        val info = VkComputePipelineCreateInfo.calloc(1, s)
        info[0].sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO).layout(layout)
        specStage(s, info[0].stage(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, shaderHandle, specValue)
        if (PIPELINE_STATS) info[0].flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
        s.mallocLong(1).also {
            VulkanMemory.checkVk(
                VK10.vkCreateComputePipelines(device, cache, info, null, it),
                "vkCreateComputePipelines($shaderResource)",
            )
            if (PIPELINE_STATS) logStats(it[0], specValue)
        }[0]
    }

    override fun destroy(program: Long) = VK10.vkDestroyPipeline(device, program, null)
    override fun close() {
        super.close(); if (ownsLayout) VK10.vkDestroyPipelineLayout(device, layout, null)
    }

    companion object {
        fun withPushConstants(context: VulkanContext, name: String, pushBytes: Int): ComputePipeline =
            context.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, pushBytes).let { l ->
                try {
                    ComputePipeline(context, name, l, VK10.VK_NULL_HANDLE, true)
                } catch (t: Throwable) {
                    VK10.vkDestroyPipelineLayout(context.vkDevice, l, null); throw t
                }
            }
    }
}

class RayGenPipeline(context: VulkanContext, name: String, layout: Long, cache: Long, specMask: Int) :
    ShaderPipeline<RayGenPipeline.Program>(context, name, layout, cache, specMask) {
    class Program(
        private val device: VkDevice,
        val pipeline: Long,
        private val sbt: DeviceBuffer,
        val rayGenAddress: Long,
        val rayGenSize: Long,
    ) : AutoCloseable {
        override fun close() {
            VK10.vkDestroyPipeline(device, pipeline, null); sbt.close()
        }
    }

    private val rtInfo: LongArray = withStack { s ->
        val rt = VkPhysicalDeviceRayTracingPipelinePropertiesKHR.calloc(s)
            .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_PROPERTIES_KHR)
        val props =
            VkPhysicalDeviceProperties2.calloc(s).sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2).pNext(rt.address())
        VK11.vkGetPhysicalDeviceProperties2(context.vkPhysicalDevice, props)
        longArrayOf(
            rt.shaderGroupHandleSize().toLong(),
            rt.shaderGroupHandleAlignment().toLong(),
            rt.shaderGroupBaseAlignment().toLong(),
            minOf(
                Integer.toUnsignedLong(rt.maxRayDispatchInvocationCount()),
                Integer.toUnsignedLong(
                    props.properties().limits().maxComputeWorkGroupCount(0),
                ) * Integer.toUnsignedLong(props.properties().limits().maxComputeWorkGroupSize(0)),
            ),
        )
    }
    private val handleSize: Int = rtInfo[0].toInt()
    private val handleAlignment: Int = rtInfo[1].toInt()
    private val baseAlignment: Int = rtInfo[2].toInt()
    val maxDispatchWidth: Long = rtInfo[3]
    fun traceIndirect(commandBuffer: VkCommandBuffer, program: Program, indirectAddress: Long) {
        VK10.vkCmdBindPipeline(commandBuffer, BIND_POINT, program.pipeline)
        withStack { s ->
            val rayGen =
                VkStridedDeviceAddressRegionKHR.calloc(s).deviceAddress(program.rayGenAddress).stride(program.rayGenSize)
                    .size(program.rayGenSize)
            KHRRayTracingPipeline.vkCmdTraceRaysIndirectKHR(
                commandBuffer,
                rayGen,
                VkStridedDeviceAddressRegionKHR.calloc(s),
                VkStridedDeviceAddressRegionKHR.calloc(s),
                VkStridedDeviceAddressRegionKHR.calloc(s),
                indirectAddress,
            )
        }
    }

    override fun build(shaderHandle: Long, specValue: Int): Program {
        val pipeline = withStack { s ->
            val stages = VkPipelineShaderStageCreateInfo.calloc(1, s)
                .also { specStage(s, it[0], KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR, shaderHandle, specValue) }
            val groups = VkRayTracingShaderGroupCreateInfoKHR.calloc(1, s).also {
                it[0].sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR)
                    .type(KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR).generalShader(0)
                    .closestHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                    .anyHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                    .intersectionShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
            }
            val info = VkRayTracingPipelineCreateInfoKHR.calloc(1, s).also {
                it[0].sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_PIPELINE_CREATE_INFO_KHR).pStages(stages)
                    .pGroups(groups).maxPipelineRayRecursionDepth(0).layout(layout); if (PIPELINE_STATS) it[0].flags(
                KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR,
            )
            }
            s.mallocLong(1).also {
                VulkanMemory.checkVk(
                    KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR(
                        device,
                        VK10.VK_NULL_HANDLE,
                        cache,
                        info,
                        null,
                        it,
                    ),
                    "vkCreateRayTracingPipelinesKHR($shaderResource)",
                )
                if (PIPELINE_STATS) logStats(it[0], specValue)
            }[0]
        }
        val block =
            VulkanMemory.alignUp(VulkanMemory.alignUp(handleSize.toLong(), handleAlignment.toLong()), baseAlignment.toLong())
        val sbt = try {
            DeviceBuffer.createHostVisible(
                device,
                block + baseAlignment,
                KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR,
                deviceAddress = true,
            )
        } catch (t: Throwable) {
            VK10.vkDestroyPipeline(device, pipeline, null); throw t
        }
        return try {
            withStack { s ->
                val handles = s.malloc(handleSize)
                VulkanMemory.checkVk(
                    KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR(
                        device,
                        pipeline,
                        0,
                        1,
                        handles,
                    ),
                    "vkGetRayTracingShaderGroupHandlesKHR",
                )
                val raw = sbt.deviceAddress(device)
                val aligned = VulkanMemory.alignUp(raw, baseAlignment.toLong())
                sbt.mapped(aligned - raw, block).put(ByteArray(Math.toIntExact(block))).put(0, handles, 0, handleSize)
                Program(device, pipeline, sbt, aligned, block)
            }
        } catch (t: Throwable) {
            sbt.close(); VK10.vkDestroyPipeline(device, pipeline, null); throw t
        }
    }

    override fun destroy(program: Program) = program.close()

    companion object {
        const val BIND_POINT = KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR
    }
}

class TextureTable(
    private val context: VulkanContext,
    pushedDescriptors: Int,
    requestedMaxCapacity: Int,
    reservedMinimum: Int,
) : AutoCloseable {
    private class Allocation(val pool: Long, val set: Long, val capacity: Int)

    private val device = context.vkDevice
    val maxCapacity: Int = withStack { s ->
        val maint = VkPhysicalDeviceMaintenance3Properties.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES)
        val idx = VkPhysicalDeviceDescriptorIndexingProperties.calloc(s)
            .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_INDEXING_PROPERTIES).pNext(maint.address())
        VK11.vkGetPhysicalDeviceProperties2(
            context.vkPhysicalDevice,
            VkPhysicalDeviceProperties2.calloc(s).sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                .pNext(idx.address()),
        )
        minOf(
            idx.maxDescriptorSetUpdateAfterBindSampledImages().toUInt().toLong() - pushedDescriptors,
            idx.maxPerStageDescriptorUpdateAfterBindSampledImages().toUInt().toLong() - pushedDescriptors,
            idx.maxPerStageUpdateAfterBindResources().toUInt().toLong() - pushedDescriptors,
            java.lang.Long.highestOneBit(idx.maxUpdateAfterBindDescriptorsInAllPools().toUInt().toLong() / 2),
            maint.maxPerSetDescriptors().toUInt().toLong(), requestedMaxCapacity.toLong(),
        ).also { check(it >= reservedMinimum) { "Insufficient sampled-image capacity" } }.toInt()
    }
    val layout: Long = withStack { s ->
        val stages =
            VK10.VK_SHADER_STAGE_COMPUTE_BIT or if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR else 0
        val binding = VkDescriptorSetLayoutBinding.calloc(1, s).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
            .descriptorCount(maxCapacity).stageFlags(stages)
        val flags = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(s)
            .sType(VK12.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO)
            .pBindingFlags(s.ints(VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT or VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT or VK12.VK_DESCRIPTOR_BINDING_VARIABLE_DESCRIPTOR_COUNT_BIT))
        val info = VkDescriptorSetLayoutCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
            .flags(VK12.VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT).pNext(flags.address()).pBindings(binding)
        s.mallocLong(1).also {
            VulkanMemory.checkVk(
                VK10.vkCreateDescriptorSetLayout(device, info, null, it),
                "vkCreateDescriptorSetLayout",
            )
        }[0]
    }
    private var allocation: Allocation? = null
    val set: Long get() = checkNotNull(allocation).set
    val capacity: Int get() = allocation?.capacity ?: 0

    fun resize(newCapacity: Int, usedEntries: Int) {
        val prev = allocation
        val next = withStack { s ->
            val out = s.mallocLong(1)
            val poolInfo = VkDescriptorPoolCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                .flags(VK12.VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT).maxSets(1).pPoolSizes(
                    VkDescriptorPoolSize.calloc(1, s).type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(newCapacity),
                )
            VulkanMemory.checkVk(VK10.vkCreateDescriptorPool(device, poolInfo, null, out), "vkCreateDescriptorPool")
            val pool = out[0]
            try {
                val count = VkDescriptorSetVariableDescriptorCountAllocateInfo.calloc(s)
                    .sType(VK12.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO)
                    .pDescriptorCounts(s.ints(newCapacity))
                VulkanMemory.checkVk(
                    VK10.vkAllocateDescriptorSets(
                        device,
                        VkDescriptorSetAllocateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                            .pNext(count.address()).descriptorPool(pool).pSetLayouts(s.longs(layout)),
                        out,
                    ),
                    "vkAllocateDescriptorSets",
                )
                Allocation(pool, out[0], newCapacity)
            } catch (t: Throwable) {
                VK10.vkDestroyDescriptorPool(device, pool, null); throw t
            }
        }
        if (prev != null) {
            try {
                withStack { s ->
                    VK10.vkUpdateDescriptorSets(
                        device,
                        null,
                        VkCopyDescriptorSet.calloc(1, s).sType(VK10.VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET).srcSet(prev.set)
                            .dstSet(next.set).descriptorCount(usedEntries),
                    )
                }
            } catch (t: Throwable) {
                VK10.vkDestroyDescriptorPool(device, next.pool, null); throw t
            }
            context.retire(context.lastSubmittedToken()) { VK10.vkDestroyDescriptorPool(device, prev.pool, null) }
        }
        allocation = next
    }

    fun writeImage(index: Int, view: Long) = withStack { s ->
        VK10.vkUpdateDescriptorSets(
            device,
            VkWriteDescriptorSet.calloc(1, s).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(0)
                .dstArrayElement(index).descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.calloc(1, s).imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)),
            null,
        )
    }

    override fun close() {
        allocation?.let { VK10.vkDestroyDescriptorPool(device, it.pool, null) }; VK10.vkDestroyDescriptorSetLayout(
            device,
            layout,
            null,
        )
    }
}

class AsyncGpuReadback(private val context: VulkanContext, private val usage: Int) : AutoCloseable {
    private var buffer: DeviceBuffer? = null
    private var mapped: ByteBuffer? = null
    private var pending: CompletionToken? = null
    private var recording = false
    val handle: Long get() = checkNotNull(buffer) { "readback not prepared" }.handle()
    fun pollIfComplete(): ByteBuffer? {
        val t = pending ?: return null; if (!context.isComplete(t)) return null; pending = null; return mapped?.clear()
    }

    fun discardCompleted() {
        pending?.let { if (context.isComplete(it)) pending = null }
    }

    fun beginRecord(size: Long): Boolean {
        recording = false; if (pending != null) return false
        if (buffer?.size() != size) {
            require(size in 1..Int.MAX_VALUE)
            val next = DeviceBuffer.createHostVisible(context.vkDevice, size, usage, preferCached = true)
            buffer?.close(); buffer = next; mapped = next.mapped().order(ByteOrder.nativeOrder())
        }
        return true
    }

    fun recordHostBarrier(command: VkCommandBuffer, srcStage: Int, srcAccess: Int, size: Long = checkNotNull(buffer).size()) {
        command.bufferBarrier(handle, size, srcStage, VK10.VK_PIPELINE_STAGE_HOST_BIT, srcAccess, VK10.VK_ACCESS_HOST_READ_BIT)
        recording = true
    }

    fun onSubmitted(token: CompletionToken) {
        if (recording) {
            pending = token; recording = false
        }
    }

    override fun close() {
        buffer?.close(); buffer = null; mapped = null; pending = null; recording = false
    }
}

package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelinePropertiesKHR
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR
import org.lwjgl.vulkan.VkPipelineInfoKHR
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import org.lwjgl.vulkan.VkStridedDeviceAddressRegionKHR
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

val PIPELINE_STATS = java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")

private val pipelineLogger = LoggerFactory.getLogger("lumina-pipeline")

sealed class ShaderPipeline<P : Any>(
    protected val context: VulkanContext,
    val shaderResource: String,
    val layout: Long,
    protected val cache: Long,
    private val specMask: Int,
) : AutoCloseable {
    protected val device: VkDevice = context.vkDevice
    private var module = ShaderModule(context, readShader(shaderResource))
    private val variants = ConcurrentHashMap<Int, P>()

    protected abstract fun build(shaderHandle: Long, specValue: Int): P
    protected abstract fun destroy(program: P)

    fun isCompiled(spec: Int): Boolean = variants.containsKey(spec and specMask)

    fun compile(spec: Int): P = variants.computeIfAbsent(spec and specMask) { build(module.handle, it) }

    fun reload(spirv: ByteArray) {
        val replacement = ShaderModule(context, spirv)
        val specs = variants.keys.toList()
        val rebuilt = HashMap<Int, P>(specs.size)
        try {
            for (spec in specs) rebuilt[spec] = build(replacement.handle, spec)
        } catch (failure: Throwable) {
            rebuilt.values.forEach(::destroy)
            replacement.close()
            throw failure
        }
        val retiredModule = module
        val retiredPrograms = specs.mapNotNull { variants.remove(it) }
        module = replacement
        variants.putAll(rebuilt)
        context.retire(context.lastSubmittedToken()) {
            retiredPrograms.forEach(::destroy)
            retiredModule.close()
        }
    }

    protected fun logPipelineStatistics(pipeline: Long, specValue: Int) = MemoryStack.stackPush().use { stack ->
        val info = VkPipelineInfoKHR.calloc(stack)
            .sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_INFO_KHR)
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
            stats.forEach {
                it.sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_STATISTIC_KHR)
            }
            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, statCount, stats)
            val text = stats.joinToString(", ") { s ->
                val value = when (s.format()) {
                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR ->
                        s.value().b32().toString()
                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR ->
                        s.value().i64().toString()
                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR ->
                        s.value().u64().toString()
                    else -> s.value().f64().toString()
                }
                "${s.nameString()}=$value"
            }
            pipelineLogger.info("{} spec {} executable {}: {}", shaderResource, specValue, executable, text)
        }
    }

    override fun close() {
        variants.values.forEach(::destroy)
        variants.clear()
        module.close()
    }
}

class ComputePipeline private constructor(
    context: VulkanContext,
    name: String,
    layout: Long,
    cache: Long,
    private val ownsLayout: Boolean,
) : ShaderPipeline<Long>(context, name, layout, cache, specMask = -1) {
    constructor(context: VulkanContext, name: String, layout: Long, cache: Long) :
        this(context, name, layout, cache, false)

    init {
        try {
            compile(0)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun bind(commandBuffer: VkCommandBuffer, spec: Int = 0) =
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, compile(spec))

    override fun build(shaderHandle: Long, specValue: Int): Long = MemoryStack.stackPush().use { stack ->
        val specEntry = VkSpecializationMapEntry.calloc(1, stack)
            .constantID(0).offset(0).size(Int.SIZE_BYTES.toLong())
        val info = VkComputePipelineCreateInfo.calloc(1, stack)
        info[0].sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO).layout(layout)
        info[0].stage()
            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
            .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
            .module(shaderHandle)
            .pName(stack.UTF8("main"))
            .pSpecializationInfo(
                VkSpecializationInfo.calloc(stack).pMapEntries(specEntry)
                    .pData(stack.malloc(Int.SIZE_BYTES).putInt(0, specValue)),
            )
        if (PIPELINE_STATS) info[0].flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(
            VK10.vkCreateComputePipelines(device, cache, info, null, handle),
            "vkCreateComputePipelines($shaderResource)",
        )
        if (PIPELINE_STATS) logPipelineStatistics(handle[0], specValue)
        handle[0]
    }

    override fun destroy(program: Long) = VK10.vkDestroyPipeline(device, program, null)

    override fun close() {
        super.close()
        if (ownsLayout) VK10.vkDestroyPipelineLayout(device, layout, null)
    }

    companion object {
        fun withPushConstants(context: VulkanContext, name: String, pushBytes: Int): ComputePipeline {
            val layout = context.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, pushBytes)
            return try {
                ComputePipeline(context, name, layout, VK10.VK_NULL_HANDLE, true)
            } catch (failure: Throwable) {
                VK10.vkDestroyPipelineLayout(context.vkDevice, layout, null)
                throw failure
            }
        }
    }
}

class RayGenPipeline(
    context: VulkanContext,
    name: String,
    layout: Long,
    cache: Long,
    specMask: Int,
) : ShaderPipeline<RayGenPipeline.Program>(context, name, layout, cache, specMask) {
    class Program(
        private val device: VkDevice,
        val pipeline: Long,
        private val sbt: DeviceBuffer,
        val rayGenAddress: Long,
        val rayGenSize: Long,
    ) : AutoCloseable {
        override fun close() {
            VK10.vkDestroyPipeline(device, pipeline, null)
            sbt.close()
        }
    }

    private val handleSize: Int
    private val handleAlignment: Int
    private val baseAlignment: Int
    val maxDispatchWidth: Long

    init {
        MemoryStack.stackPush().use { stack ->
            val rtProps = VkPhysicalDeviceRayTracingPipelinePropertiesKHR.calloc(stack)
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_PROPERTIES_KHR)
            val props = VkPhysicalDeviceProperties2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                .pNext(rtProps.address())
            VK11.vkGetPhysicalDeviceProperties2(context.vkPhysicalDevice, props)
            handleSize = rtProps.shaderGroupHandleSize()
            handleAlignment = rtProps.shaderGroupHandleAlignment()
            baseAlignment = rtProps.shaderGroupBaseAlignment()
            val limits = props.properties().limits()
            maxDispatchWidth = minOf(
                Integer.toUnsignedLong(rtProps.maxRayDispatchInvocationCount()),
                Integer.toUnsignedLong(limits.maxComputeWorkGroupCount(0)) *
                    Integer.toUnsignedLong(limits.maxComputeWorkGroupSize(0)),
            )
        }
    }

    fun traceIndirect(
        commandBuffer: VkCommandBuffer,
        program: Program,
        indirectDeviceAddress: Long,
    ) {
        VK10.vkCmdBindPipeline(commandBuffer, BIND_POINT, program.pipeline)
        MemoryStack.stackPush().use { stack ->
            val rayGen = VkStridedDeviceAddressRegionKHR.calloc(stack)
                .deviceAddress(program.rayGenAddress)
                .stride(program.rayGenSize)
                .size(program.rayGenSize)
            val empty = VkStridedDeviceAddressRegionKHR.calloc(stack)
            KHRRayTracingPipeline.vkCmdTraceRaysIndirectKHR(
                commandBuffer, rayGen, empty, empty, empty, indirectDeviceAddress,
            )
        }
    }

    override fun build(shaderHandle: Long, specValue: Int): Program {
        val pipeline = createPipeline(shaderHandle, specValue)
        return try {
            withBindingTable(pipeline)
        } catch (failure: Throwable) {
            VK10.vkDestroyPipeline(device, pipeline, null)
            throw failure
        }
    }

    override fun destroy(program: Program) = program.close()

    private fun createPipeline(shaderHandle: Long, specValue: Int): Long =
        MemoryStack.stackPush().use { stack ->
            val specEntry = VkSpecializationMapEntry.calloc(1, stack)
                .constantID(0).offset(0).size(Int.SIZE_BYTES.toLong())
            val specInfo = VkSpecializationInfo.calloc(stack)
                .pMapEntries(specEntry)
                .pData(stack.malloc(Int.SIZE_BYTES).putInt(0, specValue))

            val stages = VkPipelineShaderStageCreateInfo.calloc(1, stack)
            stages[0]
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                .module(shaderHandle)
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
                .layout(layout)
            if (PIPELINE_STATS) {
                createInfo[0].flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
            }

            val handle = stack.mallocLong(1)
            VulkanMemory.checkVk(
                KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR(
                    device, 0L, cache, createInfo, null, handle,
                ),
                "vkCreateRayTracingPipelinesKHR($shaderResource)",
            )
            if (PIPELINE_STATS) logPipelineStatistics(handle[0], specValue)
            handle[0]
        }

    private fun withBindingTable(pipeline: Long): Program {
        val rayGenBlock = alignUp(alignUp(handleSize.toLong(), handleAlignment.toLong()), baseAlignment.toLong())
        val table = DeviceBuffer.createHostVisible(
            device,
            rayGenBlock + baseAlignment,
            KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR,
            deviceAddress = true,
        )
        try {
            MemoryStack.stackPush().use { stack ->
                val handles = stack.malloc(handleSize)
                VulkanMemory.checkVk(
                    KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR(device, pipeline, 0, 1, handles),
                    "vkGetRayTracingShaderGroupHandlesKHR",
                )
                val rawAddress = table.deviceAddress(device)
                val alignedAddress = alignUp(rawAddress, baseAlignment.toLong())
                val block = table.mapped(alignedAddress - rawAddress, rayGenBlock)
                block.put(ByteArray(Math.toIntExact(rayGenBlock))).put(0, handles, 0, handleSize)
                return Program(device, pipeline, table, alignedAddress, rayGenBlock)
            }
        } catch (failure: Throwable) {
            table.close()
            throw failure
        }
    }

    companion object {
        const val BIND_POINT = KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR

        private fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) / alignment * alignment
    }
}
